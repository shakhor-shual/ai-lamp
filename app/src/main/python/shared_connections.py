"""Device-wide connections with grants in each agent's session database."""

import json
import sqlite3
import threading
from contextlib import closing, contextmanager
from pathlib import Path
from uuid import NAMESPACE_URL, uuid4, uuid5

from remote_catalog import prepare_catalog
from remote_credentials import FILENAME, initialize_store, store_path, validate_store

_LOCK = threading.RLock()
_TABLES = """CREATE TABLE IF NOT EXISTS remote_connection_grants (
    profile_id TEXT NOT NULL, operation TEXT NOT NULL, revision TEXT NOT NULL, PRIMARY KEY (profile_id, operation)
)"""
_LINKS = """CREATE TABLE IF NOT EXISTS remote_connection_links (profile_id TEXT PRIMARY KEY NOT NULL)"""
_MIGRATED = "shared_remote_catalog_id"


def _codec(codec):
    if codec is None:
        from com.ailamp.app import RemoteCredentialCodec

        return RemoteCredentialCodec()
    return codec


def _catalog_path(data_dir):
    return Path(data_dir).parent / "no_backup" / "device-connections" / "catalog.sqlite3"


def enabled_connection_grants(data_dir, database):
    """Read the active profile's grants for tool discovery without opening its vault."""
    catalog = _catalog_path(data_dir)
    try:
        with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True, timeout=0.1)) as db:
            db.execute("PRAGMA query_only=ON")
            db.execute("BEGIN")
            migrated = db.execute("SELECT value FROM alamp_meta WHERE key=?", (_MIGRATED,)).fetchone()
            if migrated:
                if not catalog.is_file():
                    return set()
                db.execute("ATTACH DATABASE ? AS catalog", (catalog.as_uri() + "?mode=ro",))
                owner = db.execute("SELECT value FROM catalog.alamp_meta WHERE key='ami_uuid'").fetchone()
                if owner != migrated:
                    return set()
                return set(db.execute("""
                    SELECT DISTINCT p.kind, g.operation FROM remote_connection_grants g
                    JOIN catalog.remote_profiles p ON p.id=g.profile_id
                    LEFT JOIN catalog.connection_revision r ON r.profile_id=g.profile_id
                    WHERE g.revision=COALESCE(r.revision,'')
                """))
            return set(db.execute("""
                SELECT DISTINCT p.kind, g.operation FROM remote_profile_permissions g
                JOIN remote_profiles p ON p.id=g.profile_id
            """))
    except sqlite3.Error:
        return set()


def _storage(data_dir):
    catalog = _catalog_path(data_dir)
    catalog.parent.mkdir(parents=True, exist_ok=True)
    vault = catalog.with_name(FILENAME)
    catalog.touch(exist_ok=True)
    owner = prepare_catalog(catalog)
    if not vault.exists():
        temporary = vault.with_name(f".{uuid4().hex}")
        try:
            initialize_store(temporary, owner)
            temporary.replace(vault)
        finally:
            temporary.unlink(missing_ok=True)
    if validate_store(vault) != owner:
        raise ValueError("Invalid shared credential store owner")
    return catalog, vault, owner


def _unique_name(db, name, agent_id):
    if db.execute("SELECT 1 FROM remote_profiles WHERE name=?", (name,)).fetchone() is None:
        return name
    label = f"{name} ({agent_id[-8:]})"
    index = 2
    while db.execute("SELECT 1 FROM remote_profiles WHERE name=?", (label,)).fetchone():
        label = f"{name} ({agent_id[-8:]} · {index})"
        index += 1
    return label


def _migrate(db, data_dir, agent_id, shared_owner, codec):
    previous = db.execute("SELECT value FROM agent.alamp_meta WHERE key=?", (_MIGRATED,)).fetchone()
    if previous == (shared_owner,):
        return
    db.execute("DELETE FROM agent.remote_connection_grants")
    db.execute("DELETE FROM agent.remote_connection_links")
    old_vault = store_path(data_dir, agent_id)
    has_vault = old_vault.is_file() and validate_store(old_vault) == agent_id
    if has_vault:
        db.execute("ATTACH DATABASE ? AS legacy", (old_vault.as_uri() + "?mode=ro",))
    _merge(db, "agent", agent_id, shared_owner, codec, has_vault=has_vault, import_grants=True)
    db.execute("INSERT OR REPLACE INTO agent.alamp_meta VALUES (?,?)", (_MIGRATED, shared_owner))


def _merge(db, source, agent_id, shared_owner, codec, *, has_vault, import_grants):
    incoming = db.execute(f"""SELECT p.id,p.name,p.kind,p.description,p.settings_json,p.vpn_profile_id,g.name
                                FROM {source}.remote_profiles p LEFT JOIN {source}.remote_groups g ON p.group_id=g.id
                                ORDER BY p.kind!='vpn',p.id""").fetchall()
    mapping = {}
    for identifier, name, kind, description, settings, vpn, group in incoming:
        decoded = json.loads(settings)
        target = identifier
        existing = db.execute("SELECT kind,settings_json FROM remote_profiles WHERE id=?", (target,)).fetchone()
        if existing and (existing[0] != kind or json.loads(existing[1]) != decoded):
            conflict = json.dumps([identifier, kind, decoded], sort_keys=True, separators=(",", ":"))
            target = str(uuid5(NAMESPACE_URL, "ai-lamp/remote-profile/" + conflict))
            existing = db.execute("SELECT kind,settings_json FROM remote_profiles WHERE id=?", (target,)).fetchone()
            if existing and (existing[0] != kind or json.loads(existing[1]) != decoded):
                raise ValueError("An imported connection conflicts with an existing local connection")
        mapping[identifier] = target
        if not existing:
            group_id = None
            if group:
                row = db.execute("SELECT id FROM remote_groups WHERE name=?", (group,)).fetchone()
                group_id = row[0] if row else str(uuid4())
                db.execute("INSERT OR IGNORE INTO remote_groups VALUES (?,?)", (group_id, group))
            db.execute("""INSERT INTO remote_profiles
                          (id,name,group_id,kind,description,settings_json,vpn_profile_id)
                          VALUES (?,?,?,?,?,?,?)""",
                       (target, _unique_name(db, name, agent_id), group_id,
                        kind, description, settings, mapping.get(vpn)))
        db.execute("INSERT OR IGNORE INTO agent.remote_connection_links VALUES (?)", (target,))
        if import_grants:
            db.execute(f"""INSERT OR IGNORE INTO agent.remote_connection_grants
                           SELECT ?,operation,COALESCE((SELECT revision FROM connection_revision WHERE profile_id=?),'')
                           FROM {source}.remote_profile_permissions WHERE profile_id=?""", (target, target, identifier))
        if has_vault:
            vault_schema = "incoming_vault" if source == "incoming" else "legacy"
            for slot, old_id, encrypted in db.execute(f"""
                    SELECT slot,c.credential_id,encrypted_value FROM {source}.remote_profile_credentials c
                    JOIN {vault_schema}.remote_credentials v ON v.credential_id=c.credential_id WHERE profile_id=?""",
                    (identifier,)).fetchall():
                if db.execute("SELECT 1 FROM remote_profile_credentials WHERE profile_id=? AND slot=?",
                              (target, slot)).fetchone():
                    continue
                codec = _codec(codec)
                new_id = str(uuid4())
                secret = bytes(codec.open(encrypted, f"{agent_id}/{old_id}"))
                encoded = bytes(codec.seal(secret, f"{shared_owner}/{new_id}"))
                db.execute("INSERT INTO vault.remote_credentials VALUES (?,1,?)", (new_id, encoded))
                db.execute("INSERT INTO remote_profile_credentials VALUES (?,?,?)", (target, slot, new_id))


@contextmanager
def connection(data_dir, database, agent_id, codec=None):
    with _LOCK:
        catalog, vault, shared_owner = _storage(data_dir)
        with closing(sqlite3.connect(catalog.as_uri() + "?mode=rw", uri=True)) as db, db:
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("ATTACH DATABASE ? AS agent", (str(database),))
            db.execute("ATTACH DATABASE ? AS vault", (str(vault),))
            db.execute(_TABLES.replace("remote_connection_grants", "agent.remote_connection_grants", 1))
            db.execute(_LINKS.replace("remote_connection_links", "agent.remote_connection_links", 1))
            db.execute("""CREATE TABLE IF NOT EXISTS connection_revision (
                          profile_id TEXT PRIMARY KEY NOT NULL,
                          revision TEXT NOT NULL)""")
            db.execute("BEGIN IMMEDIATE")
            _migrate(db, data_dir, agent_id, shared_owner, codec)
            db.commit()
            db.execute("""CREATE TEMP VIEW remote_profile_permissions AS
                          SELECT g.profile_id,g.operation FROM agent.remote_connection_grants g
                          JOIN main.remote_profiles p ON p.id=g.profile_id
                          LEFT JOIN main.connection_revision r ON r.profile_id=g.profile_id
                          WHERE g.revision=COALESCE(r.revision,'')""")
            yield db, shared_owner


def merge_portable_connections(data_dir, database, agent_id, codec, catalog, credentials):
    """Receive connections on a role-only handoff, keeping local grants and history."""
    with closing(sqlite3.connect(catalog.as_uri() + "?mode=ro", uri=True)) as source:
        source.execute("PRAGMA trusted_schema=OFF")
        if source.execute("SELECT value FROM alamp_meta WHERE key='ami_uuid'").fetchone() != (agent_id,):
            raise ValueError("Connection catalog belongs to a different agent")
        schema = {row[0] for row in source.execute("SELECT name FROM sqlite_schema WHERE type='table'")}
        if schema != {"alamp_meta", "remote_profiles", "remote_groups",
                      "remote_profile_credentials", "remote_profile_permissions"} or source.execute(
                          "SELECT 1 FROM sqlite_schema WHERE type IN ('view','trigger')",
                      ).fetchone():
            raise ValueError("Unsupported portable connection catalog")
    if validate_store(credentials, encoding=2) != agent_id:
        raise ValueError("Portable connection credentials belong to a different agent")
    from remote_credentials import convert_store

    convert_store(credentials, agent_id, codec, exporting=False)
    with connection(data_dir, database, agent_id, codec) as (db, shared_owner):
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("ATTACH DATABASE ? AS incoming", (catalog.as_uri() + "?mode=ro",))
        db.execute("ATTACH DATABASE ? AS incoming_vault", (credentials.as_uri() + "?mode=ro",))
        # A legacy vault can also be attached when initializing this device.
        _merge(db, "incoming", agent_id, shared_owner, codec, has_vault=True, import_grants=False)


def portable_connections(data_dir, database, agent_id, codec, *, target=None, credentials=None):
    """Project only the selected agent's catalog and secrets into the legacy wire format."""
    with connection(data_dir, database, agent_id, codec) as (db, shared_owner):
        selected = {row[0] for row in db.execute(
            "SELECT profile_id FROM agent.remote_connection_links UNION "
            "SELECT profile_id FROM remote_profile_permissions",
        )}
        profiles = {row[0]: row for row in db.execute("SELECT id,name,group_id,kind,description,settings_json,"
                                                      "vpn_profile_id FROM remote_profiles")}
        selected.update(profiles[key][-1] for key in tuple(selected) if key in profiles and profiles[key][-1])
        selected.intersection_update(profiles)
        rows = [profiles[key] for key in selected]
        groups = {row[2] for row in rows if row[2]}
        references = [row for row in db.execute("SELECT * FROM remote_profile_credentials") if row[0] in selected]
        if target is not None:
            grants = [row for row in db.execute("SELECT * FROM remote_profile_permissions") if row[0] in selected]
            grouped = [row for row in db.execute("SELECT * FROM remote_groups") if row[0] in groups]
            with closing(sqlite3.connect(target)) as portable, portable:
                snapshots = (
                    ("remote_groups", grouped),
                    ("remote_profiles", rows),
                    ("remote_profile_credentials", references),
                    ("remote_profile_permissions", grants),
                )
                if any(set(portable.execute(f"SELECT * FROM {table}")) != set(values)
                       for table, values in snapshots):
                    for table, _ in reversed(snapshots):
                        portable.execute(f"DELETE FROM {table}")
                    for table, values in snapshots:
                        if values:
                            marks = ",".join("?" for _ in values[0])
                            portable.executemany(f"INSERT INTO {table} VALUES ({marks})", values)
        if credentials is not None:
            initialize_store(credentials, agent_id)
            ids = {row[2] for row in references}
            with closing(sqlite3.connect(credentials)) as portable, portable:
                for identifier, value in db.execute("SELECT credential_id,encrypted_value FROM vault.remote_credentials"):
                    if identifier in ids:
                        secret = bytes(_codec(codec).open(value, f"{shared_owner}/{identifier}"))
                        portable.execute("INSERT INTO remote_credentials VALUES (?,2,?)", (identifier, secret))
