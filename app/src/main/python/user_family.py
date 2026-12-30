"""Installation owner identity and its portable profile metadata."""

import hashlib
import json
import sqlite3
import threading
import time
from contextlib import closing
from pathlib import Path
from uuid import UUID, uuid4

from nanobot.utils.file_io import write_text_atomic

_LOCK = threading.RLock()


def checked_family(value):
    if not isinstance(value, dict) or set(value) != {"user_uuid", "user_created_at"}:
        raise ValueError("Invalid user identity")
    identity, created = value["user_uuid"], value["user_created_at"]
    if (not isinstance(identity, str) or str(UUID(identity)) != identity
            or type(created) is not int or not 1 <= created <= 253402300799999):
        raise ValueError("Invalid user identity")
    return value


def _write_profile(database, family):
    with closing(sqlite3.connect(database.as_uri() + "?mode=rw", uri=True, timeout=5)) as db, db:
        db.executemany("""
            INSERT INTO alamp_meta(key,value) VALUES (?,?)
            ON CONFLICT(key) DO UPDATE SET value=excluded.value
            WHERE alamp_meta.value IS NOT excluded.value
        """, family.items())


def reconcile(data_dir, remote=None, *, database=None):
    """Choose the oldest installation identity. Imported profile metadata never votes."""
    from agent_profiles import profiles_directory

    path = Path(data_dir) / "user-family.json"
    if remote is not None:
        checked_family(remote)
    with _LOCK:
        path.parent.mkdir(parents=True, exist_ok=True)
        existing = checked_family(json.loads(path.read_text(encoding="utf-8"))) if path.exists() else None
        local = existing or {"user_uuid": str(uuid4()), "user_created_at": time.time_ns() // 1_000_000}
        family = min((local, remote), key=lambda x: (x["user_created_at"], x["user_uuid"])) if remote else local
        if family != existing:
            root = profiles_directory(data_dir)
            for marker in (root / "initial.json", *root.glob("AMI-*/profile.json")):
                if marker.is_file():
                    profile = Path(json.loads(marker.read_text(encoding="utf-8"))["database"])
                    if profile.is_file():
                        _write_profile(profile, family)
            write_text_atomic(path, json.dumps(family) + "\n")
        if database is not None:
            _write_profile(database, family)
        return family


def exchange(data_dir, payload=None):
    return json.dumps(reconcile(data_dir, json.loads(payload) if payload is not None else None))


def proof_challenge(family, nonce, purpose):
    family = checked_family(family)
    message = f"ailamp-family-{purpose}-v1:{nonce}:{family['user_uuid']}:{family['user_created_at']}"
    return hashlib.sha256(message.encode()).hexdigest()[:48]


def family_reply(data_dir, remote, nonce, signer):
    family = reconcile(data_dir, remote)
    challenge = proof_challenge(family, nonce, "reply")
    return {"family": family, "key": str(signer.publicKey()), "proof": str(signer.signPairResponse(challenge))}
