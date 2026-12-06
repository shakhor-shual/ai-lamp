"""IMAP operations and the on-device approval queue for mail mutations."""

import imaplib
import re
import smtplib
import time
from collections import OrderedDict
from datetime import date
from email import policy
from email.message import EmailMessage
from email.parser import BytesParser
from email.utils import formatdate, make_msgid
from pathlib import Path
from threading import Lock
from uuid import uuid4

from mail_connection import imap_session, smtp_session

_UID = re.compile(r"[1-9][0-9]{0,9}")
_ADDRESS = re.compile(r"[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+\.[A-Za-z0-9-]+")
_MAX_GROUP = 2000
_TTL = 900
_lock = Lock()
_entries = OrderedDict()


class MailError(ValueError):
    pass


def _quoted(text):
    if not isinstance(text, str) or any(ord(char) < 32 or ord(char) == 127 for char in text):
        raise MailError("Invalid mailbox or search text.")
    return '"' + text.replace("\\", "\\\\").replace('"', '\\"') + '"'


def _ok(reply):
    status, payload = reply
    if status != "OK":
        raise MailError("The mail server rejected the operation.")
    return payload


def _folders(client):
    folders = {}
    for value in _ok(client.list()):
        if not isinstance(value, bytes):
            continue
        match = re.fullmatch(rb'\(([^)]*)\) (?:NIL|"(?:\\.|[^"])*") (.+)', value)
        if not match:
            continue
        flags = match[1].decode("ascii", "replace").lower().split()
        if "\\noselect" in flags:
            continue
        raw = match[2].decode("ascii", "replace")
        if raw.startswith('"') and raw.endswith('"'):
            raw = re.sub(r"\\(.)", r"\1", raw[1:-1])
        folders[raw] = flags
    return folders


def _select(client, folder, *, readonly=True):
    try:
        folder.encode("ascii")
    except UnicodeEncodeError:
        raise MailError("Use the exact folder identifier returned by folders.") from None
    _ok(client.select(_quoted(folder), readonly=readonly))
    _, values = client.response("UIDVALIDITY")
    if not values or not values[-1] or not values[-1].isdigit():
        raise MailError("The server did not return a stable folder identifier.")
    return values[-1].decode("ascii")


def _criteria(options):
    terms = []
    encoding = None
    for key in ("sender", "subject"):
        value = options.get(key)
        if value:
            if len(value) > 200:
                raise MailError("Search text is too long.")
            quoted = _quoted(value)
            if not quoted.isascii():
                encoding = "UTF-8"
            terms.extend(("FROM" if key == "sender" else "SUBJECT", quoted.encode("utf-8")))
    for key in ("since", "before"):
        if options.get(key):
            day = date.fromisoformat(options[key])
            month = "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split()[day.month-1]
            terms.extend((key.upper(), f"{day.day:02}-{month}-{day.year:04}"))
    if options.get("unread"):
        terms.append("UNSEEN")
    return (["CHARSET", encoding] if encoding else []) + (terms or ["ALL"])


def _messages(client, uids, fields):
    if not uids:
        return []
    entries = []
    values = _ok(client.uid("FETCH", ",".join(uids), fields))
    for index, value in enumerate(values):
        if not isinstance(value, tuple):
            continue
        metadata, content = value
        # A server may place UID either before the literal or after it.
        trailer = values[index + 1] if index + 1 < len(values) else b""
        if isinstance(trailer, bytes) and not re.match(rb"^\d+ \(", trailer):
            metadata += b" " + trailer
        match = re.search(rb"\bUID (\d+)\b", metadata)
        if match:
            entries.append((match[1].decode("ascii"), content))
    return entries


def _headers(client, uids):
    results = []
    fields = "(UID BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE)])"
    for uid, data in _messages(client, uids, fields):
        message = BytesParser(policy=policy.default).parsebytes(data, headersonly=True)
        results.append({"uid": uid, **{
            key.lower(): str(message.get(key, ""))[:300] for key in ("From", "Subject", "Date")
        }})
    return sorted(results, key=lambda row: int(row["uid"]), reverse=True)


def list_folders(settings, password):
    with imap_session(settings, password) as client:
        return [{"id": name, "flags": flags} for name, flags in _folders(client).items()]


def search(settings, password, folder, options):
    limit = options.get("limit", 10)
    if type(limit) is not int or not 1 <= limit <= 20:
        raise MailError("Limit must be between 1 and 20.")
    with imap_session(settings, password) as client:
        generation = _select(client, folder)
        values = _ok(client.uid("SEARCH", *_criteria(options)))
        uids = (values[0] or b"").decode("ascii").split()
        uids = tuple(sorted({uid for uid in uids if _UID.fullmatch(uid)}, key=int))
        return generation, uids, _headers(client, uids[-limit:])


def read(settings, password, folder, generation, uid):
    with imap_session(settings, password) as client:
        if _select(client, folder) != generation:
            raise MailError("The folder changed. Search again.")
        values = _ok(client.uid("FETCH", uid, "(UID RFC822.SIZE)"))
        size = next((match for value in values if isinstance(value, bytes)
                     and (match := re.search(rb"RFC822\.SIZE (\d+)", value))), None)
        if size is None:
            raise MailError("The message is no longer in this folder.")
        if int(size[1]) > 1024 * 1024:
            raise MailError("The message exceeds the 1 MiB reading limit.")
        entries = _messages(client, (uid,), "(UID BODY.PEEK[])")
        if not entries:
            raise MailError("The message is no longer in this folder.")
        message = BytesParser(policy=policy.default).parsebytes(entries[0][1])
        body = message.get_body(preferencelist=("plain",))
        if body is None:
            body = message.get_body(preferencelist=("html",))
        text = str(body.get_content()) if body else ""
        return {"uid": uid, "subject": str(message.get("Subject", ""))[:300],
                "from": str(message.get("From", ""))[:300], "text": text[:12000],
                "truncated": len(text) > 12000}


def trash(settings, password, folder, generation, uids):
    with imap_session(settings, password) as client:
        capabilities = b" ".join(_ok(client.capability())).upper().split()
        if b"MOVE" not in capabilities:
            raise MailError("The server does not support safe IMAP MOVE.")
        target = next((name for name, flags in _folders(client).items() if "\\trash" in flags), None)
        if target is None or target == folder:
            raise MailError("No distinct Trash folder was advertised by the server.")
        if _select(client, folder, readonly=False) != generation:
            raise MailError("The folder changed. Search again.")
        groups = []
        first = previous = int(uids[0])
        for uid in map(int, uids[1:]):
            if uid != previous + 1:
                groups.append(f"{first}:{previous}" if first != previous else str(first))
                first = uid
            previous = uid
        groups.append(f"{first}:{previous}" if first != previous else str(first))
        _ok(client.uid("MOVE", ",".join(groups), _quoted(target)))
    return {"status": "done", "requested": len(uids), "folder": target}


def compose(workspace, address, options):
    recipients = options.get("to") or []
    subject = options.get("subject", "")
    body = options.get("body", "")
    attachments = options.get("attachments") or []
    if not 1 <= len(recipients) <= 10 or any(not _ADDRESS.fullmatch(item) for item in recipients):
        raise MailError("Enter 1 to 10 recipient email addresses.")
    if not _ADDRESS.fullmatch(address) or len(subject) > 300 or len(body) > 20000:
        raise MailError("Invalid sender, subject or body length.")
    if len(attachments) > 5:
        raise MailError("Attach at most five workspace files.")
    message = EmailMessage(policy=policy.SMTP)
    message["From"] = address
    message["To"] = ", ".join(recipients)
    message["Subject"] = subject
    message["Date"] = formatdate()
    message["Message-ID"] = make_msgid(domain=address.rsplit("@", 1)[1])
    message.set_content(body)
    names = []
    remaining = 5 * 1024 * 1024
    root = Path(workspace).resolve(strict=True)
    for path in attachments:
        source = (root / path).resolve(strict=True)
        if not source.is_relative_to(root) or not source.is_file():
            raise MailError("Attachments must be files inside the workspace.")
        with source.open("rb") as stream:
            data = stream.read(remaining + 1)
        if len(data) > remaining:
            raise MailError("Attachments exceed 5 MiB.")
        remaining -= len(data)
        names.append(source.name)
        message.add_attachment(data, maintype="application", subtype="octet-stream", filename=source.name)
    return message, {"to": recipients, "subject": subject, "body": body, "attachments": names}


def send(settings, password, message):
    with smtp_session(settings, password) as client:
        refused = client.send_message(message)
    return {"status": "partial" if refused else "done", "refused": list(refused)}


def _prune():
    now = time.monotonic()
    for key in tuple(_entries):
        if _entries[key]["expires"] <= now and _entries[key]["state"] != "running":
            del _entries[key]


def store(owner, fingerprint, action, summary, payload):
    with _lock:
        _prune()
        if len(_entries) >= 24:
            finished = next((key for key, entry in _entries.items()
                             if entry["state"] not in ("pending", "running")), None)
            if finished is None:
                raise MailError("The mail queue is full. Review pending requests on the phone.")
            del _entries[finished]
        if action == "send" and sum(e["action"] == "send" and e["state"] in ("pending", "running")
                                    for e in _entries.values()) >= 5:
            raise MailError("Review pending outgoing messages before adding more.")
        key = uuid4().hex
        _entries[key] = dict(owner=owner, fingerprint=fingerprint, action=action, summary=summary,
                             payload=payload, expires=time.monotonic() + _TTL,
                             state="selection" if action == "selection" else "pending")
        return key


def selection(owner, fingerprint, key):
    with _lock:
        _prune()
        entry = _entries.get(key)
        if (entry is None or entry["owner"] != owner or entry["fingerprint"] != fingerprint
                or entry["state"] != "selection"):
            raise MailError("Search again to make a fresh selection.")
        return entry["payload"]


def discard_disabled(owner, profile_id, grants):
    with _lock:
        _prune()
        for entry in _entries.values():
            if (entry["owner"] == owner and entry["fingerprint"][0] == profile_id
                    and entry["state"] == "pending"
                    and f'mail_{entry["action"]}_confirm' not in grants):
                entry.update(state="rejected", payload=None, result={"status": "rejected"})


def has_pending():
    with _lock:
        _prune()
        return any(entry["state"] == "pending" for entry in _entries.values())


def pending_ids(owner):
    with _lock:
        _prune()
        return [key for key, entry in _entries.items()
                if entry["owner"] == owner and entry["state"] == "pending"]


def pending(owner):
    with _lock:
        _prune()
        return [dict(id=key, action=entry["action"], **entry["summary"])
                for key, entry in _entries.items() if entry["owner"] == owner and entry["state"] == "pending"]


def state(owner, key):
    with _lock:
        _prune()
        entry = _entries.get(key)
        if entry is None or entry["owner"] != owner or entry["action"] == "selection":
            return {"status": "unknown"}
        return entry.get("result") or {"status": entry["state"]}


def approve(owner, key, confirmed, perform):
    with _lock:
        _prune()
        entry = _entries.get(key)
        if entry is None or entry["owner"] != owner or entry["state"] != "pending":
            return {"status": "unknown"}
        entry["state"] = "running"
    result = {"status": "failed"}
    try:
        result = perform(entry) if confirmed else {"status": "rejected"}
    except MailError as error:
        result = {"status": "failed", "error": str(error)}
    except (imaplib.IMAP4.error, smtplib.SMTPException, OSError):
        result = {"status": "failed", "error": "Mail operation failed. Check the mailbox before retrying."}
    finally:
        with _lock:
            entry.update(state=result["status"], payload=None, result=result, expires=time.monotonic() + _TTL)
    return result
