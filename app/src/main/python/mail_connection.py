"""TLS mail connections for user-configured profiles."""

import imaplib
import os
import re
import smtplib
import ssl
from contextlib import contextmanager, suppress
from email import policy
from email.parser import BytesHeaderParser

import certifi

PRESETS = {
    "gmail": ("imap.gmail.com", "smtp.gmail.com", "465", "tls"),
    "yandex": ("imap.ya.ru", "smtp.yandex.ru", "465", "tls"),
    "mailru": ("imap.mail.ru", "smtp.mail.ru", "465", "tls"),
    "yahoo": ("imap.mail.yahoo.com", "smtp.mail.yahoo.com", "465", "tls"),
    "wp": ("imap.wp.pl", "smtp.wp.pl", "465", "tls"),
    "onet": ("imap.poczta.onet.pl", "smtp.poczta.onet.pl", "465", "tls"),
    "icloud": ("imap.mail.me.com", "smtp.mail.me.com", "587", "starttls"),
}


def _tls():
    return ssl.create_default_context(cafile=os.environ.get("SSL_CERT_FILE") or certifi.where())


def _password(settings, password):
    if settings.get("preset") == "gmail":
        compact = "".join(password.split())
        if re.fullmatch(r"[a-zA-Z0-9]{16}", compact):
            return compact
    return password


@contextmanager
def imap_session(settings, password):
    client = imaplib.IMAP4_SSL(settings["imap_host"], int(settings["imap_port"]),
                              ssl_context=_tls(), timeout=6)
    try:
        client.login(settings["username"], _password(settings, password))
        yield client
    finally:
        with suppress(OSError, imaplib.IMAP4.error):
            client.logout()


@contextmanager
def inbox(settings, password):
    with imap_session(settings, password) as client:
        status, _ = client.select("INBOX", readonly=True)
        if status != "OK":
            raise imaplib.IMAP4.error("Could not open INBOX")
        yield client


@contextmanager
def smtp_session(settings, password):
    if settings["smtp_security"] == "tls":
        client = smtplib.SMTP_SSL(settings["smtp_host"], int(settings["smtp_port"]),
                                  context=_tls(), timeout=6)
    else:
        client = smtplib.SMTP(settings["smtp_host"], int(settings["smtp_port"]), timeout=6)
    try:
        if settings["smtp_security"] == "starttls":
            client.starttls(context=_tls())
        client.login(settings["username"], _password(settings, password))
        yield client
    finally:
        with suppress(smtplib.SMTPException, OSError):
            client.quit()
        client.close()


def check(settings, password):
    try:
        with inbox(settings, password):
            pass
    except imaplib.IMAP4.abort:
        return "mail_imap_failed"
    except imaplib.IMAP4.error:
        return "mail_imap_denied"
    except ssl.SSLError:
        return "mail_tls_failed"
    except (OSError, ValueError):
        return "mail_imap_failed"
    if not settings["smtp_host"]:
        return "mail_imap_ok"
    try:
        with smtp_session(settings, password):
            pass
    except (smtplib.SMTPException, OSError, ValueError):
        return "mail_smtp_failed"
    return "mail_both_ok"


def recent_headers(settings, password, limit):
    with inbox(settings, password) as client:
        status, values = client.status("INBOX", "(MESSAGES)")
        match = re.search(rb"\bMESSAGES (\d+)", values[0] or b"") if status == "OK" else None
        if not match:
            raise imaplib.IMAP4.error("Could not get message count")
        total = int(match[1])
        if not total:
            return []
        status, values = client.fetch(f"{max(1, total - limit + 1)}:{total}",
                                      "(BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE)])")
        if status != "OK":
            raise imaplib.IMAP4.error("Could not fetch headers")
        parser = BytesHeaderParser(policy=policy.default)
        messages = []
        for value in values:
            if isinstance(value, tuple):
                header = parser.parsebytes(value[1])
                messages.append({key: str(header.get(key, ""))[:300] for key in ("From", "Subject", "Date")})
        return list(reversed(messages[-limit:]))
