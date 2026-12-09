"""Management and connection tests for the active agent's remote profiles."""

import base64
import hashlib
import hmac
import io
import ipaddress
import json
import re
import socket
import sqlite3
from contextlib import closing, contextmanager
from uuid import uuid4

import httpx

from remote_catalog import MAIL_ACTION_GRANTS, MAIL_ACTIONS, MAIL_MODES, prepare_catalog
from remote_credentials import store_path, validate_store

_FIELDS = {
    "mail": ("preset", "username", "imap_host", "imap_port", "smtp_host", "smtp_port", "smtp_security"),
    "ssh": ("host", "port", "username", "directory", "fingerprint", "auth"),
    "http": ("url", "test_path", "auth", "header"),
    "vpn": ("host", "port", "hub", "username"),
    "smb": ("host", "port", "share", "directory", "domain", "username", "auth"),
}
_SLOTS = {
    "mail": {"password": ("password",)},
    "ssh": {"none": (), "password": ("password",), "key": ("private_key", "key_passphrase")},
    "http": {"none": (), "bearer": ("api_token",), "header": ("api_token",)},
    "vpn": {"password": ("password",)},
    "smb": {"none": (), "password": ("password",)},
}


class ProfileError(ValueError):
    pass


def _active(data_dir):
    from start_gateway import _gateway_paths
    if _gateway_paths is None:
        raise ProfileError("unavailable")
    database = _gateway_paths[1]
    owner = prepare_catalog(database)
    return database, owner, store_path(data_dir, owner)


def _connect(path):
    return sqlite3.connect(path.as_uri() + "?mode=rw", uri=True)


def _list(db):
    result = []
    for profile_id, name, kind, description, group, settings in db.execute("""
        SELECT p.id, p.name, p.kind, p.description, COALESCE(g.name, ''), p.settings_json
        FROM remote_profiles p LEFT JOIN remote_groups g ON p.group_id=g.id
        ORDER BY g.name COLLATE NOCASE, p.name COLLATE NOCASE
    """):
        slots = [slot for slot, in db.execute(
            "SELECT slot FROM remote_profile_credentials WHERE profile_id=?", (profile_id,)
        )]
        permissions = {operation for operation, in db.execute(
            "SELECT operation FROM remote_profile_permissions WHERE profile_id=?", (profile_id,)
        )}
        mail_modes = {
            action: next((mode for mode in MAIL_MODES if f"{action}_{mode}" in permissions), "none")
            for action in MAIL_ACTIONS
        }
        result.append(dict(id=profile_id, name=name, kind=kind, description=description,
                           group=group, settings=json.loads(settings), slots=slots,
                           mail_read=kind == "mail",
                           http_request="http_request" in permissions,
                           smb_read="smb_read" in permissions,
                           smb_write="smb_write" in permissions,
                           access_mode="full" if "ssh_exec" in permissions else (
                               "read_only" if "ssh_sftp_readonly" in permissions else "none"
                           ), **mail_modes))
    return result


def _settings(kind, submitted):
    raw = submitted.get("settings", {})
    settings = {field: str(raw.get(field, "")).strip() for field in _FIELDS[kind]}
    if kind == "mail":
        from mail_connection import PRESETS

        preset = settings["preset"]
        if preset in PRESETS:
            imap, smtp, port, security = PRESETS[preset]
            settings.update(imap_host=imap, imap_port="993", smtp_host=smtp,
                            smtp_port=port, smtp_security=security)
        elif preset != "custom":
            raise ProfileError("invalid")
        if not re.fullmatch(r"[^@\s]+@[^@\s]+", settings["username"]):
            raise ProfileError("invalid")
        if raw.get("smtp_enabled") is not True:
            settings.update(smtp_host="", smtp_port="", smtp_security="")
        elif not settings["smtp_host"] or settings["smtp_security"] not in ("tls", "starttls"):
            raise ProfileError("invalid")
        for protocol in ("imap", "smtp"):
            host, port = settings[f"{protocol}_host"], settings[f"{protocol}_port"]
            if protocol == "smtp" and not host:
                continue
            if (not host or any(c.isspace() or c in "/@\\\0" for c in host)
                    or not port.isascii() or not port.isdecimal() or not 1 <= int(port) <= 65535):
                raise ProfileError("invalid")
        settings["auth"] = "password"
        return settings
    if kind == "vpn":
        settings.update(driver="softether", auth="password")
        pin = str(raw.get("certificate_pin", "")).replace(":", "").strip().lower()
        if pin and (len(pin) != 64 or any(c not in "0123456789abcdef" for c in pin)):
            raise ProfileError("invalid")
        settings["certificate_pin"] = pin
        settings["auto_reconnect"] = raw.get("auto_reconnect") is True
        settings["udp_acceleration"] = raw.get("udp_acceleration") is True
        try:
            routes = [ipaddress.IPv4Network(route, strict=False) for route in str(raw.get("routes", "")).split()]
        except ValueError:
            raise ProfileError("invalid_vpn_routes") from None
        if any(route.prefixlen == 0 for route in routes):
            raise ProfileError("invalid_vpn_routes")
        settings["routes"] = " ".join(map(str, routes))
    if settings["auth"] not in _SLOTS[kind]:
        raise ProfileError("invalid")
    if kind in ("ssh", "vpn", "smb"):
        host = settings["host"]
        if not host or any(c.isspace() or c in "/@" for c in host):
            raise ProfileError("invalid")
        try:
            port = int(settings["port"])
        except ValueError:
            raise ProfileError("invalid") from None
        requires_username = kind != "smb" or settings["auth"] == "password"
        if not 1 <= port <= 65535 or (requires_username and not settings["username"]):
            raise ProfileError("invalid")
        settings["port"] = str(port)
        if kind == "smb":
            share = settings["share"]
            folder = settings["directory"].replace("\\", "/")
            if not share or any(c in share for c in "/\\\0") or folder.startswith("/") or ".." in folder.split("/"):
                raise ProfileError("invalid")
            if "\0" in folder:
                raise ProfileError("invalid")
            settings["directory"] = folder.strip("/")

        if kind == "ssh" and settings["fingerprint"] and not re.fullmatch(
            r"SHA256:[A-Za-z0-9+/]{43}", settings["fingerprint"]
        ):
            raise ProfileError("invalid")
    else:
        url = httpx.URL(settings["url"])
        if (url.scheme not in ("http", "https") or not url.host or url.userinfo
                or url.fragment or url.query):
            raise ProfileError("invalid")
        if settings["auth"] != "none" and url.scheme != "https":
            raise ProfileError("https_required")
        path = settings["test_path"] or "/"
        if not path.startswith("/") or path.startswith("//") or "\\" in path or "#" in path:
            raise ProfileError("invalid")
        settings["test_path"] = path
        if settings["auth"] == "header":
            header = settings["header"]
            if not re.fullmatch(r"[A-Za-z0-9-]+", header) or header.lower() in (
                "host", "content-length", "transfer-encoding", "connection", "proxy-authorization",
            ):
                raise ProfileError("invalid")
    return settings


def _binding(kind, settings):
    fields = {
        "ssh": ("host", "port", "username", "fingerprint", "auth"),
        "http": ("url", "auth", "header"),
        "vpn": ("host", "port", "hub", "username"),
        "smb": ("host", "port", "share", "domain", "username", "auth"),
    }
    if kind == "mail":
        return tuple(settings[field] for field in _FIELDS[kind])
    return tuple(settings.get(field, "") for field in fields[kind])


def _same_connection(kind, previous, settings):
    if _binding(kind, previous) == _binding(kind, settings):
        return True
    if kind != "mail" or previous.get("smtp_host"):
        return False

    # A legacy incoming-only preset now gains its built-in SMTP endpoint.
    from mail_connection import PRESETS

    preset = settings["preset"]
    return preset in PRESETS and all(previous.get(field) == settings[field]
                                    for field in ("preset", "username", "imap_host", "imap_port"))


def _secret_map(db, profile_id):
    return dict(db.execute(
        "SELECT slot, credential_id FROM remote_profile_credentials WHERE profile_id=?", (profile_id,)
    ))


class HostKeyRequired(ProfileError):
    pass


@contextmanager
def ssh_connection(settings, secrets):
    import paramiko

    class PinPolicy(paramiko.MissingHostKeyPolicy):
        def missing_host_key(self, client, hostname, key):
            fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(key.asbytes()).digest()).decode().rstrip("=")
            if not settings["fingerprint"]:
                raise HostKeyRequired(fingerprint)
            if not hmac.compare_digest(fingerprint, settings["fingerprint"]):
                raise ProfileError("host_mismatch")

    key = None
    if secrets.get("private_key"):
        for key_type in (paramiko.Ed25519Key, paramiko.RSAKey, paramiko.ECDSAKey):
            try:
                key = key_type.from_private_key(io.StringIO(secrets["private_key"]),
                                                password=secrets.get("key_passphrase"))
                break
            except (paramiko.SSHException, ValueError):
                continue
        if key is None:
            raise ProfileError("key")
    with closing(paramiko.SSHClient()) as client:
        client.set_missing_host_key_policy(PinPolicy())
        client.connect(settings["host"], int(settings["port"]), settings["username"],
                       password=secrets.get("password"), pkey=key,
                       look_for_keys=False, allow_agent=False, timeout=5,
                       banner_timeout=5, auth_timeout=5, channel_timeout=5)
        yield client


def _ssh_test(settings, secrets):
    import paramiko

    try:
        with ssh_connection(settings, secrets) as client:
            if settings["directory"]:
                with closing(client.open_sftp()) as sftp:
                    sftp.get_channel().settimeout(5)
                    sftp.chdir(settings["directory"])
                    sftp.listdir(".")
    except HostKeyRequired as error:
        return {"status": "fingerprint", "fingerprint": str(error)}
    except paramiko.AuthenticationException:
        return {"status": "auth"}
    except (socket.timeout, OSError, paramiko.SSHException):
        return {"status": "connection"}
    return {"status": "ok"}


def _http_headers(settings, secrets):
    key = secrets.get("api_token", "")
    headers = {}
    if settings["auth"] == "bearer":
        headers["Authorization"] = f"Bearer {key}"
    elif settings["auth"] == "header":
        headers[settings["header"]] = key
    return headers


def _http_test(settings, secrets):
    headers = _http_headers(settings, secrets)
    with httpx.Client(timeout=6, follow_redirects=False, trust_env=False) as client:
        with client.stream("GET", settings["url"].rstrip("/") + settings["test_path"], headers=headers) as response:
            return {"status": "ok" if response.is_success else "http", "http": response.status_code}


def read_profile_secrets(db, owner, codec, references, secrets):
    for slot, credential_id in references.items():
        if slot not in secrets or secrets[slot]:
            continue
        row = db.execute(
            "SELECT encrypted_value FROM vault.remote_credentials WHERE credential_id=? AND encryption_version=1",
            (credential_id,),
        ).fetchone()
        if row is not None:
            secrets[slot] = bytes(codec.open(row[0], f"{owner}/{credential_id}")).decode()


def _test_mail(db, owner, vault, submitted, codec):
    settings = _settings("mail", submitted)
    secrets = {"password": submitted.get("secrets", {}).get("password", "")}
    if not secrets["password"] and submitted.get("id"):
        previous = next((row for row in _list(db) if row["id"] == submitted["id"]), None)
        if (previous and previous["kind"] == "mail"
                and _same_connection("mail", previous["settings"], settings)):
            try:
                if validate_store(vault) != owner:
                    raise ValueError("Invalid credential store owner")
                db.execute("ATTACH DATABASE ? AS vault", (vault.as_uri() + "?mode=ro",))
                read_profile_secrets(db, owner, codec, _secret_map(db, previous["id"]), secrets)
            except Exception:
                raise ProfileError("mail_vault_failed") from None
    if not secrets["password"]:
        raise ProfileError("credentials_required")
    from mail_connection import check

    return {"status": check(settings, secrets["password"])}


def _mail_signal():
    from mail_actions import has_pending, pending_ids
    from start_gateway import _gateway_paths

    if _gateway_paths is None or not has_pending():
        return {"requests": []}
    with closing(_connect(_gateway_paths[1])) as db:
        row = db.execute("SELECT value FROM alamp_meta WHERE key='ami_uuid'").fetchone()
    return {"requests": pending_ids(row[0]) if row else []}


def _mail_grants(settings, submitted):
    enabled = []
    for action in MAIL_ACTIONS:
        mode = submitted.get(action, "none")
        if mode not in ("none", *MAIL_MODES):
            raise ProfileError("invalid")
        if mode != "none" and (action != "mail_send" or settings.get("smtp_host")):
            enabled.append(f"{action}_{mode}")
    return enabled


def _set_agent_permissions(db, submitted):
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("BEGIN IMMEDIATE")
    profile_id = submitted.get("id")
    profile = next((row for row in _list(db) if row["id"] == profile_id), None)
    if profile is None or profile["kind"] != submitted.get("kind"):
        raise ProfileError("unavailable")
    kind = profile["kind"]
    if kind == "mail":
        operations = ("mail_read", *MAIL_ACTION_GRANTS)
        enabled = _mail_grants(profile["settings"], submitted)
    elif kind == "http":
        operations = ("http_request",)
        enabled = ["http_request"] if submitted.get("http_request") is True else []
    elif kind == "smb":
        operations = ("smb_read", "smb_write")
        enabled = [key for key in operations if submitted.get(key) is True]
    elif kind == "ssh":
        operations = ("ssh_exec", "ssh_read", "ssh_edit", "ssh_sftp_readonly")
        mode = submitted.get("access_mode", "none")
        if mode not in ("none", "read_only", "full"):
            raise ProfileError("invalid")
        if mode != "none" and not profile["settings"].get("fingerprint"):
            raise ProfileError("unpinned")
        enabled = {"none": [], "read_only": ["ssh_sftp_readonly"], "full": ["ssh_exec"]}[mode]
    else:
        raise ProfileError("invalid")
    placeholders = ",".join("?" for _ in operations)
    db.execute(f"DELETE FROM remote_profile_permissions WHERE profile_id=? "
               f"AND operation IN ({placeholders})", (profile_id, *operations))
    db.executemany("INSERT INTO remote_profile_permissions VALUES (?, ?)",
                   ((profile_id, grant) for grant in enabled))
    if kind == "mail":
        from mail_actions import discard_disabled

        owner = db.execute("SELECT value FROM alamp_meta WHERE key='ami_uuid'").fetchone()
        db.commit()
        if owner:
            discard_disabled(owner[0], profile_id, enabled)
    return {"status": "ok"}


def manage(data_dir, operation, payload, codec):
    submitted = {}
    try:
        submitted = json.loads(payload)
        if operation == "mail_signal":
            return json.dumps(_mail_signal())
        if operation in ("mail_pending", "mail_approve", "mail_reject"):
            from mail_inbox_tool import manage_mail
            return json.dumps(manage_mail(data_dir, operation, submitted, codec))
        database, owner, vault = _active(data_dir)
        with closing(_connect(database)) as db, db:
            if operation == "list":
                groups = sorted((name for name, in db.execute("SELECT name FROM remote_groups")),
                                key=str.casefold)
                return json.dumps({"profiles": _list(db), "groups": groups})
            if operation == "agent_permissions":
                return json.dumps(_set_agent_permissions(db, submitted))
            if operation == "test" and submitted.get("kind") == "mail":
                return json.dumps(_test_mail(db, owner, vault, submitted, codec))
            db.execute("PRAGMA foreign_keys = ON")
            db.execute("ATTACH DATABASE ? AS vault", (str(vault),))
            if validate_store(vault) != owner:
                raise ProfileError("unavailable")
            profile_id = submitted.get("id", "")
            previous = next((p for p in _list(db) if p["id"] == profile_id), None)
            if profile_id and previous is None:
                raise ProfileError("unavailable")
            if operation == "load_form_secrets":
                if previous is None or previous["kind"] != submitted.get("kind"):
                    raise ProfileError("unavailable")
                settings = previous["settings"]
                slots = _SLOTS[previous["kind"]].get(settings.get("auth", "password"), ())
                secrets = {slot: "" for slot in slots if slot != "private_key"}
                read_profile_secrets(db, owner, codec, _secret_map(db, profile_id), secrets)
                return json.dumps({"status": "ok", "secrets": secrets})
            if operation == "delete":
                db.execute("DELETE FROM remote_profiles WHERE id=?", (profile_id,))
                _remove_orphans(db)
                return json.dumps({"status": "ok"})
            kind = submitted["kind"]
            settings = _settings(kind, submitted)
            same = previous is not None and previous["kind"] == kind and _same_connection(
                kind, previous["settings"], settings,
            )
            previous_secrets = _secret_map(db, profile_id) if same else {}
            secrets = {slot: submitted.get("secrets", {}).get(slot, "") for slot in _SLOTS[kind][settings["auth"]]}
            if secrets.get("private_key") and not secrets.get("key_passphrase"):
                previous_secrets.pop("key_passphrase", None)

            if operation == "prepare_vpn" and kind == "vpn":
                if not settings["routes"] or not settings["hub"]:
                    raise ProfileError("invalid")
                read_profile_secrets(db, owner, codec, previous_secrets, secrets)
                if not secrets.get("password"):
                    raise ProfileError("credentials_required")
                return json.dumps({"status": "ok", "settings": settings, "password": secrets["password"]})

            if operation == "test":
                read_profile_secrets(db, owner, codec, previous_secrets, secrets)
                if kind != "vpn" and settings["auth"] != "none" and not any(
                    secrets.get(slot) for slot in ("password", "private_key", "api_token")
                ) and (kind != "ssh" or settings["fingerprint"]):
                    raise ProfileError("credentials_required")
                if kind == "ssh":
                    return json.dumps(_ssh_test(settings, secrets))
                if kind == "http":
                    return json.dumps(_http_test(settings, secrets))
                if kind == "smb":
                    from com.ailamp.app import SmbConnectionCheck

                    status = SmbConnectionCheck().test(
                        settings["host"], int(settings["port"]), settings["share"],
                        settings["directory"], settings["domain"], settings["username"],
                        secrets.get("password", ""), settings["auth"] == "none",
                    )
                    return json.dumps({"status": str(status)})
                raise ProfileError("vpn_pending")

            name = settings["username"] if kind == "mail" else submitted.get("name", "").strip()
            if kind == "mail" and not (secrets["password"] or previous_secrets.get("password")):
                raise ProfileError("credentials_required")
            mail_grants = _mail_grants(settings, submitted) if kind == "mail" else []
            if operation != "save" or not name:
                raise ProfileError("invalid")
            access_mode = submitted.get("access_mode", "none") if kind == "ssh" else "none"
            if access_mode not in ("none", "read_only", "full"):
                raise ProfileError("invalid")
            if access_mode != "none" and not settings["fingerprint"]:
                raise ProfileError("unpinned")
            profile_id = profile_id or str(uuid4())
            group = submitted.get("group", "").strip()
            group_id = None
            if kind == "mail":
                db.execute("BEGIN IMMEDIATE")
                if any(row["id"] != profile_id and row["kind"] == "mail"
                       and row["name"].casefold() == name.casefold() for row in _list(db)):
                    raise ProfileError("conflict")
            if group:
                if kind != "mail":
                    db.execute("BEGIN IMMEDIATE")
                groups = {name: identifier for identifier, name in db.execute("SELECT id, name FROM remote_groups")}
                group_id = groups.get(group) or next(
                    (identifier for name, identifier in groups.items() if name.casefold() == group.casefold()), None,
                )
                if group_id is None:
                    group_id = str(uuid4())
                    db.execute("INSERT INTO remote_groups VALUES (?, ?)", (group_id, group))
            db.execute("""INSERT INTO remote_profiles (id,name,group_id,kind,description,settings_json)
                       VALUES (?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                       name=excluded.name, group_id=excluded.group_id, kind=excluded.kind,
                       description=excluded.description, settings_json=excluded.settings_json""",
                       (profile_id, name, group_id, kind, submitted.get("description", "").strip(),
                        json.dumps(settings)))
            db.execute("DELETE FROM remote_profile_credentials WHERE profile_id=?", (profile_id,))
            for slot, secret in secrets.items():
                credential_id = previous_secrets.get(slot)
                if secret:
                    credential_id = str(uuid4())
                    encrypted = bytes(codec.seal(secret.encode(), f"{owner}/{credential_id}"))
                    if len(encrypted) > 65536:
                        raise ProfileError("invalid")
                    db.execute("INSERT INTO vault.remote_credentials VALUES (?,1,?)", (credential_id, encrypted))
                if credential_id:
                    db.execute("INSERT INTO remote_profile_credentials VALUES (?,?,?)",
                               (profile_id, slot, credential_id))
            db.execute("DELETE FROM remote_profile_permissions WHERE profile_id=? AND operation IN "
                       "('ssh_exec','ssh_read','ssh_edit','ssh_sftp_readonly','smb_read','smb_write','mail_read')", (profile_id,))
            if access_mode != "none":
                grant = "ssh_exec" if access_mode == "full" else "ssh_sftp_readonly"
                db.execute("INSERT INTO remote_profile_permissions VALUES (?, ?)", (profile_id, grant))
            if kind == "smb":
                for permission in ("smb_read", "smb_write"):
                    if submitted.get(permission) is True:
                        db.execute("INSERT INTO remote_profile_permissions VALUES (?, ?)", (profile_id, permission))
            if kind == "http" and not same:
                db.execute("DELETE FROM remote_profile_permissions WHERE profile_id=? AND operation='http_request'",
                           (profile_id,))
            if kind == "mail":
                placeholders = ",".join("?" for _ in MAIL_ACTION_GRANTS)
                db.execute(f"DELETE FROM remote_profile_permissions WHERE profile_id=? "
                           f"AND operation IN ({placeholders})", (profile_id, *MAIL_ACTION_GRANTS))
                db.executemany("INSERT INTO remote_profile_permissions VALUES (?, ?)",
                               ((profile_id, grant) for grant in mail_grants))
            _remove_orphans(db)
            if kind == "mail":
                from mail_actions import discard_disabled

                db.commit()
                discard_disabled(owner, profile_id, mail_grants if same and not secrets["password"] else ())
            return json.dumps({"status": "ok", "id": profile_id})
    except ProfileError as error:
        return json.dumps({"status": str(error)})
    except sqlite3.IntegrityError:
        return json.dumps({"status": "conflict"})
    except httpx.HTTPError:
        return json.dumps({"status": "connection"})
    except (ValueError, KeyError):
        return json.dumps({"status": "invalid"})
    except Exception as error:
        if operation != "test" or submitted.get("kind") != "mail":
            raise
        from pathlib import Path
        from traceback import extract_tb

        frames = extract_tb(error.__traceback__)[-5:]
        location = " > ".join(f"{Path(frame.filename).name}:{frame.lineno}" for frame in frames)
        print(f"Mail connection test failed: {type(error).__name__} at {location}", flush=True)
        return json.dumps({"status": "mail_test_failed"})


def _remove_orphans(db):
    db.execute("""DELETE FROM vault.remote_credentials
                  WHERE credential_id NOT IN (SELECT credential_id FROM remote_profile_credentials)""")
