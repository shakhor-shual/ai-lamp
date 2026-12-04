"""Private per-agent storage for credentials used by remote connections."""

import sqlite3
from contextlib import closing
from pathlib import Path

from remote_catalog import checked_agent_id

FILENAME = "remote_credentials.sqlite3"
TEMPLATE = "remote_credentials_template.sqlite3"
SCHEMA_VERSION = 1


def initialize_store(path, agent_id=None):
    if agent_id is not None:
        checked_agent_id(agent_id)
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("""CREATE TABLE remote_credentials_meta (
            key TEXT PRIMARY KEY NOT NULL, value TEXT
        )""")
        db.execute("""CREATE TABLE remote_credentials (
            credential_id TEXT PRIMARY KEY NOT NULL,
            encryption_version INTEGER NOT NULL CHECK (encryption_version > 0),
            encrypted_value BLOB NOT NULL
        )""")
        db.executemany("INSERT INTO remote_credentials_meta VALUES (?, ?)",
                       (("ami_uuid", agent_id), ("schema_version", str(SCHEMA_VERSION))))


def store_path(data_dir, agent_id):
    return Path(data_dir).parent / "no_backup" / "agents" / checked_agent_id(agent_id) / FILENAME


def bind_store(path, agent_id):
    checked_agent_id(agent_id)
    if validate_store(path) not in (None, agent_id):
        raise ValueError("Credential store belongs to a different agent")
    with closing(sqlite3.connect(path.as_uri() + "?mode=rw", uri=True)) as db, db:
        db.execute("UPDATE remote_credentials_meta SET value=? WHERE key='ami_uuid' AND value IS NULL",
                   (agent_id,))


def validate_store(path, *, allow_legacy=False, encoding=1):
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as db:
        db.execute("PRAGMA trusted_schema = OFF")
        entries = set(db.execute("SELECT type, name FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%'"))
        if allow_legacy and entries == {("table", "ssh_credentials")}:
            if db.execute("PRAGMA quick_check").fetchall() == [("ok",)] and not db.execute(
                "SELECT EXISTS(SELECT 1 FROM ssh_credentials)"
            ).fetchone()[0]:
                return None
        if entries != {("table", "remote_credentials"), ("table", "remote_credentials_meta")}:
            raise ValueError("Unsupported credential store")
        for table, expected in (
            ("remote_credentials", [("credential_id", "TEXT"), ("encryption_version", "INTEGER"),
                                    ("encrypted_value", "BLOB")]),
            ("remote_credentials_meta", [("key", "TEXT"), ("value", "TEXT")]),
        ):
            if [(row[1], row[2]) for row in db.execute(f"PRAGMA table_info({table})")] != expected:
                raise ValueError("Unsupported credential store schema")
        meta = dict(db.execute("SELECT key, value FROM remote_credentials_meta"))
        if (set(meta) != {"ami_uuid", "schema_version"}
                or meta["schema_version"] != str(SCHEMA_VERSION)
                or db.execute("PRAGMA quick_check").fetchall() != [("ok",)]
                or db.execute("""SELECT EXISTS(SELECT 1 FROM remote_credentials
                    WHERE encryption_version != ? OR typeof(encrypted_value) != 'blob'
                        OR length(encrypted_value) NOT BETWEEN 1 AND 65536)""", (encoding,)).fetchone()[0]):
            raise ValueError("Unsupported credential store data")
        return checked_agent_id(meta["ami_uuid"]) if meta["ami_uuid"] is not None else None


def convert_store(path, owner, codec, *, exporting):
    source_version, target_version = (1, 2) if exporting else (2, 1)
    if validate_store(path, encoding=source_version) != owner:
        raise ValueError("Credential store belongs to a different agent")
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("PRAGMA secure_delete = ON")
        rows = db.execute("SELECT credential_id, encrypted_value FROM remote_credentials").fetchall()
        for credential_id, data in rows:
            if codec is None:
                raise ValueError("Credential codec is unavailable")
            binding = f"{owner}/{credential_id}"
            value = codec.open(data, binding) if exporting else codec.seal(data, binding)
            db.execute("UPDATE remote_credentials SET encryption_version=?, encrypted_value=? WHERE credential_id=?",
                       (target_version, bytes(value), credential_id))
