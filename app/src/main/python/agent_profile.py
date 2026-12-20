"""Metadata for the active AI-Lamp agent."""

from contextlib import closing
from datetime import datetime, timezone
import sqlite3
from uuid import uuid4

_EDITABLE = ("user_name", "user_gender", "agent_name", "agent_gender", "agent_language")


def edit_profile(path, operation, fields, avatar_action, avatar, *, prompt_digests=None):
    uri = path.as_uri() + "?mode=rw"
    with closing(sqlite3.connect(uri, uri=True, timeout=5)) as db, db:
        if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='alamp_meta'").fetchone():
            if operation == "read":
                return {"profile_unavailable": True}
            raise ValueError("Agent metadata table is missing")
        if operation == "save":
            db.execute("BEGIN IMMEDIATE")
            values = []
            for name in _EDITABLE:
                if name not in fields:
                    continue
                value = fields[name]
                if value is not None:
                    if not isinstance(value, str) or len(value) > 120:
                        raise ValueError("Invalid agent profile text")
                    value = value.strip() or None
                if name.endswith("_gender") and value not in (None, "male", "female"):
                    raise ValueError("Invalid grammatical gender")
                values.append((name, value))

            if avatar_action == "replace":
                avatar = bytes(avatar)
                if not 0 < len(avatar) <= 256 * 1024 or avatar[8:12] != b"WEBP":
                    raise ValueError("Invalid agent avatar")
                values.append(("agent_avatar", avatar))
            elif avatar_action == "remove":
                values.append(("agent_avatar", None))
            elif avatar_action != "keep":
                raise ValueError("Unknown agent avatar action")
            if prompt_digests is not None:
                values.append(("personalized_prompt_digests", prompt_digests))

            db.executemany("""
                INSERT INTO alamp_meta VALUES (?, ?)
                ON CONFLICT(key) DO UPDATE SET value=excluded.value
            """, values)
            db.executemany("""
                INSERT INTO alamp_meta VALUES (?, ?)
                ON CONFLICT(key) DO UPDATE SET value=excluded.value
                WHERE value IS NULL OR trim(value) = ''
            """, (("ami_uuid", f"AMI-{uuid4()}"), ("created_at", datetime.now(timezone.utc).isoformat())))
        elif operation != "read":
            raise ValueError("Unknown agent profile operation")
        return dict(db.execute("""
            SELECT key, CASE
                WHEN key != 'agent_avatar' THEN value
                WHEN typeof(value)='blob' AND length(value) BETWEEN 1 AND 1048576 THEN value
            END
            FROM alamp_meta
            WHERE key IN ('ami_uuid', 'user_name', 'user_gender', 'agent_name', 'agent_gender', 'agent_language', 'agent_avatar')
        """))
