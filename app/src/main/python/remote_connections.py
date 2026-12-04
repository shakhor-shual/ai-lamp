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

from remote_catalog import prepare_catalog
from remote_credentials import store_path, validate_store

_FIELDS = {
    "ssh": ("host", "port", "username", "directory", "fingerprint", "auth"),
    "http": ("url", "test_path", "auth", "header"),
    "vpn": ("host", "port", "hub", "username"),
    "smb": ("host", "port", "share", "directory", "domain", "username", "auth"),
}
_SLOTS = {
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
        result.append(dict(id=profile_id, name=name, kind=kind, description=description,
                           group=group, settings=json.loads(settings), slots=slots,
                           access_mode="full" if "ssh_exec" in permissions else (
                               "read_only" if "ssh_sftp_readonly" in permissions else "none"
                           )))
    return result


def _settings(kind, submitted):
    raw = submitted.get("settings", {})
    settings = {field: str(raw.get(field, "")).strip() for field in _FIELDS[kind]}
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
    return tuple(settings.get(field, "") for field in fields[kind])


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


def _http_test(settings, secrets):
    key = secrets.get("api_token", "")
    headers = {}
    if settings["auth"] == "bearer":
        headers["Authorization"] = f"Bearer {key}"
    elif settings["auth"] == "header":
        headers[settings["header"]] = key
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


def manage(data_dir, operation, payload, codec):
    try:
        database, owner, vault = _active(data_dir)
        submitted = json.loads(payload)
        with closing(_connect(database)) as db, db:
            if operation == "list":
                groups = sorted((name for name, in db.execute("SELECT name FROM remote_groups")),
                                key=str.casefold)
                return json.dumps({"profiles": _list(db), "groups": groups})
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
            same = previous is not None and previous["kind"] == kind and (
                _binding(kind, previous["settings"]) == _binding(kind, settings)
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

            name = submitted.get("name", "").strip()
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
            if group:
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
                       "('ssh_exec','ssh_read','ssh_edit','ssh_sftp_readonly')", (profile_id,))
            if access_mode != "none":
                grant = "ssh_exec" if access_mode == "full" else "ssh_sftp_readonly"
                db.execute("INSERT INTO remote_profile_permissions VALUES (?, ?)", (profile_id, grant))
            _remove_orphans(db)
            return json.dumps({"status": "ok", "id": profile_id})
    except ProfileError as error:
        return json.dumps({"status": str(error)})
    except sqlite3.IntegrityError:
        return json.dumps({"status": "conflict"})
    except httpx.HTTPError:
        return json.dumps({"status": "connection"})
    except (ValueError, KeyError):
        return json.dumps({"status": "invalid"})


def _remove_orphans(db):
    db.execute("""DELETE FROM vault.remote_credentials
                  WHERE credential_id NOT IN (SELECT credential_id FROM remote_profile_credentials)""")
