"""Public connection catalog and agent identity in the sessions database."""

import sqlite3
from contextlib import closing
from datetime import datetime, timezone
from uuid import UUID, uuid4

PROFILE_SCHEMA = """CREATE TABLE IF NOT EXISTS remote_profiles (
        id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL UNIQUE,
        group_id TEXT REFERENCES remote_groups(id) ON DELETE SET NULL,
        kind TEXT NOT NULL CHECK (kind IN ('ssh', 'http', 'vpn', 'smb')),
        description TEXT NOT NULL DEFAULT '',
        settings_json TEXT NOT NULL DEFAULT '{}' CHECK (json_type(settings_json) = 'object'),
        vpn_profile_id TEXT REFERENCES remote_profiles(id) ON DELETE SET NULL
    )"""

CATALOG_SCHEMA = (
    """CREATE TABLE IF NOT EXISTS remote_groups (
        id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL UNIQUE
    )""",
    PROFILE_SCHEMA,
    """CREATE TABLE IF NOT EXISTS remote_profile_credentials (
        profile_id TEXT NOT NULL REFERENCES remote_profiles(id) ON DELETE CASCADE,
        slot TEXT NOT NULL, credential_id TEXT NOT NULL,
        PRIMARY KEY (profile_id, slot)
    )""",
    """CREATE TABLE IF NOT EXISTS remote_profile_permissions (
        profile_id TEXT NOT NULL REFERENCES remote_profiles(id) ON DELETE CASCADE,
        operation TEXT NOT NULL,
        PRIMARY KEY (profile_id, operation)
    )""",
)


def checked_agent_id(value):
    if not isinstance(value, str) or not value.startswith("AMI-"):
        raise ValueError("Invalid AMI UUID")
    if value != f"AMI-{UUID(value[4:])}":
        raise ValueError("Invalid AMI UUID")
    return value


def prepare_catalog(database, *, assign_identity=True, revoke_remote_permissions=False):
    with closing(sqlite3.connect(database.as_uri() + "?mode=rw", uri=True)) as db, db:
        db.execute("BEGIN IMMEDIATE")
        db.execute("CREATE TABLE IF NOT EXISTS alamp_meta (key TEXT PRIMARY KEY NOT NULL, value)")
        row = db.execute("SELECT value FROM alamp_meta WHERE key = 'ami_uuid'").fetchone()
        agent_id = row[0] if row else None
        if not agent_id and assign_identity:
            agent_id = f"AMI-{uuid4()}"
            db.execute("INSERT OR REPLACE INTO alamp_meta VALUES ('ami_uuid', ?)", (agent_id,))
            db.execute("""INSERT INTO alamp_meta VALUES ('created_at', ?)
                          ON CONFLICT(key) DO UPDATE SET value=excluded.value
                          WHERE value IS NULL OR trim(value) = ''""",
                       (datetime.now(timezone.utc).isoformat(),))
        if agent_id is not None:
            checked_agent_id(agent_id)
        existing = db.execute(
            "SELECT sql FROM sqlite_schema WHERE name='remote_profiles' AND type='table'"
        ).fetchone()
        if existing and "'smb'" not in existing[0]:
            # Keep profile IDs and all referencing rows when extending the kind constraint.
            db.execute(PROFILE_SCHEMA.replace("IF NOT EXISTS remote_profiles", "remote_profiles_upgrade", 1))
            columns = "id, name, group_id, kind, description, settings_json, vpn_profile_id"
            db.execute(f"INSERT INTO remote_profiles_upgrade ({columns}) SELECT {columns} FROM remote_profiles")
            db.execute("DROP TABLE remote_profiles")
            db.execute("ALTER TABLE remote_profiles_upgrade RENAME TO remote_profiles")
        for statement in CATALOG_SCHEMA:
            db.execute(statement)
        if revoke_remote_permissions:
            db.execute("DELETE FROM remote_profile_permissions WHERE operation IN ('ssh_exec','ssh_read','ssh_edit','ssh_sftp_readonly')")
        return agent_id
