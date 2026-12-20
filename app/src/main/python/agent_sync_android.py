"""Experimental paired Android transfer of the session database and owner."""

import hashlib
import json
from http.client import HTTPConnection
from pathlib import Path
import re
import shutil
import sqlite3
from contextlib import closing, nullcontext
import tempfile
import time
from uuid import uuid4

import agent_sync_wire as wire
from agent_export import snapshot_database
from agent_sync_role import RoleJournal
from remote_catalog import checked_agent_id


PATH = "/sqlite-sync"
PROTOCOL = wire.SIGNING_PROTOCOL


def _journal(data_dir):
    directory = Path(data_dir).parent / "no_backup"
    directory.mkdir(exist_ok=True)
    return RoleJournal(directory / "agent-db-role.sqlite3")


def background_role_allowed(data_dir, agent_id, device_id):
    """External channels and cron run on the confirmed owner or a standalone gateway."""
    try:
        return _journal(data_dir).runtime_role(agent_id, device_id)[0] != "passive"
    except (OSError, sqlite3.Error):
        return False


def runtime_role(data_dir, device_id):
    agent = current_agent()
    return _journal(data_dir).runtime_role(agent, device_id)[0] if agent else None


def idle_compaction_policy(data_dir, agent_id, device_id):
    """Return a gate for lifespan of a gateway, which stops before role commits."""
    directory = Path(data_dir).parent / "no_backup"
    journal = directory / "agent-db-role.sqlite3"
    try:
        if journal.is_file():
            owner = _journal(data_dir).owner(agent_id)
            if owner is not None:
                return lambda: owner[0] == device_id
    except (OSError, sqlite3.Error):
        return lambda: False

    def standalone():
        # Pairing can happen while this gateway is running. Standalone agents
        # keep their configured compaction until a peer is paired.
        try:
            peers = json.loads((directory / "lan-transfer-peers.json").read_text())
        except FileNotFoundError:
            return True
        except (OSError, ValueError):
            return False
        return isinstance(peers, dict) and not peers

    return standalone


def _identity(database):
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
        row = db.execute("SELECT value FROM alamp_meta WHERE key = 'ami_uuid'").fetchone()
    if row is None:
        raise ValueError("Database has no agent identity")
    return checked_agent_id(row[0])


def _check_database(database, expected, *, normalize_journal=True):
    from agent_import import validate_database
    from nanobot.session.sqlite_store import _SCHEMA_MIGRATIONS
    import os

    if _identity(database) != expected:
        raise ValueError("Agent identity changed")
    validate_database(database, len(_SCHEMA_MIGRATIONS), os.getenv("SQLITE_VEC_SO_PATH"),
                      normalize_journal=normalize_journal)


def _database_fingerprint(database):
    """Hash a stable SQLite file after including any committed WAL pages."""
    wal = database.with_name(database.name + "-wal")
    journal = database.with_name(database.name + "-journal")
    try:
        with closing(sqlite3.connect(database.as_uri() + "?mode=rw", uri=True, timeout=0)) as db:
            if wal.exists() and wal.stat().st_size:
                busy, _, _ = db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
                if busy:
                    return None
            db.execute("BEGIN IMMEDIATE")
            if journal.exists() or (wal.exists() and wal.stat().st_size):
                return None
            with database.open("rb") as source:
                header = source.read(100)
                if len(header) != 100 or not header.startswith(b"SQLite format 3\0"):
                    return None
                page_size = int.from_bytes(header[16:18], "big")
                if page_size == 1:
                    page_size = 65536
                page_count = int.from_bytes(header[28:32], "big")
                if not page_size or not page_count or database.stat().st_size != page_count * page_size:
                    return None
                # SQLite rsync may change these bookkeeping counters and the
                # writer's SQLite version. The verified page count stays in the hash.
                digest = hashlib.sha256(header[:24] + header[28:92])
                for block in iter(lambda: source.read(1024 * 1024), b""):
                    digest.update(block)
                return digest.hexdigest()
    except (OSError, sqlite3.Error):
        return None


def _has_sqlite_sidecars(database):
    return any(database.with_name(database.name + suffix).exists()
               for suffix in ("-wal", "-shm", "-journal"))


def _try_switch_database(staged, database):
    """Use a same-filesystem rename when the stopped gateway has released SQLite."""
    if _has_sqlite_sidecars(staged):
        return False

    with closing(sqlite3.connect(database.as_uri() + "?mode=rw", uri=True, timeout=0)) as target:
        try:
            # SQLite checkpoints and removes WAL itself when it can acquire
            # the required locks. Never unlink the files to force the switch.
            mode, = target.execute("PRAGMA journal_mode=DELETE").fetchone()
            if mode != "delete":
                return False
            target.execute("BEGIN EXCLUSIVE")
        except sqlite3.OperationalError as error:
            if getattr(error, "sqlite_errorcode", 0) & 0xFF in (sqlite3.SQLITE_BUSY, sqlite3.SQLITE_LOCKED):
                return False
            raise
        if _has_sqlite_sidecars(database):
            return False
        staged.chmod(database.stat().st_mode & 0o777)
        staged.replace(database)
    return True


def _apply_database(staged, database):
    """Switch the checked file, with transactional backup for a busy database."""
    if _try_switch_database(staged, database):
        print("LAN SQLite apply: atomic file switch", flush=True)
        return

    print("LAN SQLite apply: SQLite backup fallback", flush=True)
    deadline = time.monotonic() + 10

    def progress(status, _remaining, _total):
        if status in (sqlite3.SQLITE_BUSY, sqlite3.SQLITE_LOCKED) and time.monotonic() >= deadline:
            raise TimeoutError("The local database is still busy")

    with closing(sqlite3.connect(staged.as_uri() + "?mode=ro", uri=True)) as source:
        with closing(sqlite3.connect(database.as_uri() + "?mode=rw", uri=True, timeout=1)) as target:
            source.backup(target, pages=128, progress=progress, sleep=0.1)


def restore_paired_database(data_dir, archive_path, local_id, expected_agent):
    """Replace the owner's database from a paired copy without a role handoff."""
    from agent_import import retarget_session_workspaces, unpack_archive
    from start_gateway import database_transfer

    journal = _journal(data_dir)
    with database_transfer(data_dir) as (workspace, database):
        agent = _identity(database)
        owner = journal.owner(agent)
        if agent != expected_agent or owner is None or owner[0] != local_id:
            raise ValueError("Only the confirmed owner can restore this agent's database")
        with tempfile.TemporaryDirectory(prefix="db-restore-", dir=database.parent) as directory:
            stage = Path(directory)
            unpack_archive(Path(archive_path), stage, only={"config.json", "sessions.sqlite3"})
            staged = stage / "sessions.sqlite3"
            _check_database(staged, agent)
            source_workspace = json.loads((stage / "config.json").read_text(encoding="utf-8"))
            source_workspace = source_workspace.get("agents", {}).get("defaults", {}).get("workspace")
            if isinstance(source_workspace, str):
                retarget_session_workspaces(staged, workspace, [source_workspace])
            backup = journal.path.parent / f"database-before-restore-{uuid4().hex}.sqlite3"
            backup_stage = stage / "previous.sqlite3"
            snapshot_database(database, backup_stage)
            backup_stage.replace(backup)
            _apply_database(staged, database)
    return True


def current_agent():
    from start_gateway import _gateway_paths

    return _identity(_gateway_paths[1]) if _gateway_paths is not None else None


def current_owner(data_dir, agent):
    return _journal(data_dir).owner(agent) if agent is not None else None


def status(data_dir):
    owner = current_owner(data_dir, current_agent())
    return owner[0] if owner else None


def _history_hashes(database):
    """Compare original records, ignoring local row IDs and derived search indexes."""
    from collections import Counter

    hashes = Counter()
    queries = {
        "sessions": "SELECT key FROM sessions",
        "messages": "SELECT session_key, position, record FROM messages",
        "history": "SELECT session_key, turn_ordinal, position, kind, record FROM history_entries",
        "memories": "SELECT session_key, seq, role, content, timestamp, tool_calls, extra FROM memories",
        "archives": "SELECT key, archived_at FROM session_archives",
        "pending": "SELECT session_key, kind, position, record FROM pending_inputs",
    }
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
        db.execute("BEGIN")
        for table, query in queries.items():
            for row in db.execute(query):
                encoded = json.dumps((table, *row), ensure_ascii=False, separators=(",", ":")).encode()
                hashes[hashlib.sha256(encoded).hexdigest()] += 1
    return hashes


def _send_history(connection, database):
    from itertools import islice

    records = iter(_history_hashes(database).items())
    while batch := list(islice(records, 128)):
        wire.send_json(connection, batch)
    wire.send_json(connection, [])


def _contains_history(stream, database):
    remaining = _history_hashes(database)
    contains = True
    while batch := wire.read_json(stream):
        for digest, count in batch:
            if type(count) is not int or count < 1:
                raise ValueError("Invalid history record count")
            if remaining[digest] < count:
                contains = False
            remaining[digest] -= count
    return contains


def serve(handler, peer, nonce, peer_key):
    from start_gateway import database_transfer

    server = handler.server
    executable = server.sqlite_rsync
    if executable is None:
        handler._json(404, {"status": "unsupported"})
        return
    with wire.upgraded_server(handler, nonce) as (secure, stream):
        incoming = wire.authenticate_client(
            secure, stream, peer_key, fingerprint=True,
            components=server.credential_codec is not None, cron_components=True, role_only=True, independent_role=True,
            role_connections=server.credential_codec is not None,
        )
        journal = _journal(server.data_dir)
        transfer = incoming["transfer"]
        if not isinstance(transfer, str) or not re.fullmatch(r"[a-f0-9]{32}", transfer):
            raise ValueError("Invalid handoff identifier")
        record = journal.status(transfer)
        if record:
            if record[1:3] != (server.identity, peer):
                raise ValueError("Handoff belongs to another device")
            if record[-1] == "committed":
                wire.send_json(secure, {"receipt": record})
            else:
                journal.abort(transfer)
                wire.send_json(secure, {"aborted": True})
            return
        secure.settimeout(35)
        server.signer.setDatabaseHandoff(True)
        try:
            role_only = incoming.get("role_only") is True
            if journal.has_divergent_history(incoming["agent"]):
                if incoming.get("independent_role") is not True:
                    raise ValueError("Update the paired device to preserve divergent history")
                role_only = True
            components = not role_only and incoming.get("components") is True and server.credential_codec is not None
            cron_components = components and incoming.get("cron_components") is True
            role_connections = role_only and incoming.get("role_connections") is True and server.credential_codec is not None
            with database_transfer(server.data_dir, include_files=components) as paths:
                workspace, database = paths[:2]
                agent = _identity(database)
                if incoming["agent"] != agent:
                    raise ValueError("The paired device carries a different agent")
                owner, epoch = journal.bootstrap(agent, server.identity)
                if owner != server.identity:
                    wire.send_json(secure, {"error": "source_not_owner"})
                    return
                proposal = (agent, owner, peer, epoch, uuid4().hex)
                journal.prepare(transfer, *proposal)
                try:
                    if components:
                        from shared_connections import portable_connections

                        portable_connections(server.data_dir, database, agent, server.credential_codec, target=database)
                    direct = incoming.get("direct") is True
                    remote_fingerprint = incoming.get("database_fingerprint")
                    unchanged = (
                        direct
                        and isinstance(remote_fingerprint, str)
                        and re.fullmatch(r"[a-f0-9]{64}", remote_fingerprint) is not None
                        and remote_fingerprint == _database_fingerprint(database)
                    )
                    wire.send_json(secure, {"proposal": proposal, "workspace": str(workspace),
                                           "direct": direct, "unchanged": unchanged,
                                           "components": components, "cron_components": cron_components,
                                           "role_only": role_only, "role_connections": role_connections})
                    if components:
                        from agent_sync_components import send_components

                        send_components(secure, stream, paths, server.data_dir, agent,
                                        server.credential_codec, server.cache_dir, include_cron=cron_components)
                    if role_only:
                        _send_history(secure, database)
                        if role_connections:
                            from agent_sync_components import send_role_connections

                            send_role_connections(secure, server.data_dir, database, agent,
                                                  server.credential_codec, server.cache_dir)
                    elif unchanged:
                        print("LAN SQLite unchanged: rsync skipped (source)", flush=True)
                    else:
                        synced = wire.run_rsync(secure, stream, executable, database, origin=True)
                        if direct:
                            wire.send_json(secure, {"rsync": synced})
                        elif not synced:
                            raise RuntimeError("SQLite rsync reported an error")
                    request = wire.read_json(stream)
                    if not role_only and direct and not unchanged and request == {"full": transfer}:
                        with tempfile.TemporaryDirectory(prefix="lan-snapshot-", dir=server.cache_dir) as directory:
                            snapshot = Path(directory) / "sessions.sqlite3"
                            snapshot_database(database, snapshot)
                            wire.send_database(secure, snapshot)
                        request = wire.read_json(stream)
                    if role_only and request == {"ready": transfer, "divergent": True}:
                        journal.preserve_divergent_history(agent)
                        request = {"ready": transfer}
                    if request != {"ready": transfer}:
                        raise ValueError("Replica was not applied")
                    receipt = journal.commit(transfer, proposal)
                    wire.send_json(secure, {"receipt": receipt})
                finally:
                    journal.abort(transfer)
        finally:
            server.signer.setDatabaseHandoff(False)


def _receive_snapshot(secure, stream, executable, database, workspace, agent, transfer, response):
    from agent_import import retarget_session_workspaces

    started = time.monotonic()
    if response.get("direct") is True:
        synced = wire.run_rsync(secure, stream, executable, database, origin=False)
        source_synced = wire.read_json(stream).get("rsync") is True
        if synced and source_synced:
            try:
                _check_database(database, agent, normalize_journal=False)
                retarget_session_workspaces(database, workspace, [response["workspace"]])
            except (OSError, sqlite3.Error, ValueError, RuntimeError) as error:
                print(f"LAN SQLite direct validation failed ({type(error).__name__})", flush=True)
            else:
                print(f"LAN SQLite direct pickup: {time.monotonic() - started:.2f}s", flush=True)
                return
        wire.send_json(secure, {"full": transfer})
        print("LAN SQLite requesting full snapshot", flush=True)

    with tempfile.TemporaryDirectory(prefix="db-handoff-", dir=database.parent) as directory:
        staged = Path(directory) / "sessions.sqlite3"
        if response.get("direct") is True:
            max_bytes = min(16 * 1024**3, shutil.disk_usage(database.parent).free)
            wire.receive_database(stream, staged, max_bytes)
        else:
            snapshot_database(database, staged)
            if not wire.run_rsync(secure, stream, executable, staged, origin=False):
                raise RuntimeError("SQLite rsync reported an error")
        _check_database(staged, agent)
        retarget_session_workspaces(staged, workspace, [response["workspace"]])
        _apply_database(staged, database)
    print(f"LAN SQLite staged pickup: {time.monotonic() - started:.2f}s", flush=True)


def receive(data_dir, executable, local_ip, address, port, local_id, peer, payload, signer, codec=None, role_only=False):
    from start_gateway import database_transfer

    journal = _journal(data_dir)
    with database_transfer(data_dir, include_files=codec is not None) as paths:
        workspace, database = paths[:2]
        agent = _identity(database)
        role_only = role_only or journal.has_divergent_history(agent)
        transfer = journal.pending_transfer(agent, peer, local_id) or uuid4().hex
        http = HTTPConnection(address, int(port), timeout=12, source_address=(local_ip, 0))
        try:
            with wire.upgraded_client(http, PATH, payload, peer) as secure, secure.makefile("rb", buffering=0) as stream:
                hello = wire.read_json(stream)
                challenge = hello["challenge"]
                if not re.fullmatch(r"[a-f0-9]{48}", challenge):
                    raise ValueError("Invalid database migration challenge")
                if role_only and hello.get("independent_role") is not True:
                    raise ValueError("Для передачи роли без замены истории обновите оба устройства.")
                fingerprint = None
                if hello.get("fingerprint") is True and journal.status(transfer) is None:
                    fingerprint = _database_fingerprint(database)
                wire.send_json(secure, {"transfer": transfer, "agent": agent, "direct": True,
                                        "components": not role_only and codec is not None and hello.get("components") is True,
                                        "role_only": role_only,
                                        "independent_role": True,
                                        "role_connections": codec is not None and hello.get("role_connections") is True,
                                        "cron_components": hello.get("cron_components") is True,
                                        "database_fingerprint": fingerprint,
                                        "proof": str(signer.signPairResponse(challenge))})
                response = wire.read_json(stream)
                if response.get("error") == "source_not_owner":
                    raise ValueError("The source does not own the active role")
                if response.get("aborted"):
                    journal.abort(transfer)
                    raise ValueError("Previous handoff was not committed; retry migration")
                if "receipt" in response:
                    accepted = tuple(response["receipt"])
                    if accepted[-1] != "committed":
                        raise ValueError("Invalid ownership receipt")
                    journal.commit(transfer, accepted[:-1])
                    return True
                proposal = tuple(response["proposal"])
                if proposal[:3] != (agent, peer, local_id) or len(proposal) != 5:
                    raise ValueError("Unexpected handoff proposal")
                if journal.status(transfer) is not None:
                    # The source never committed the earlier attempt. Keep the
                    # applied copy and require a new explicit request.
                    journal.abort(transfer)
                    raise ValueError("Previous handoff was not committed; retry migration")
                journal.bootstrap(agent, peer)
                journal.prepare(transfer, *proposal)
                applied = False
                try:
                    response_role_only = response.get("role_only") is True
                    divergent = False
                    if role_only and not response_role_only:
                        raise ValueError("Peer did not accept a role-only handoff")
                    if response_role_only:
                        divergent = not _contains_history(stream, database)
                        if divergent:
                            journal.preserve_divergent_history(agent)
                        if response.get("role_connections") is True:
                            if codec is None or hello.get("role_connections") is not True:
                                raise ValueError("Role transfer credential codec is unavailable")
                            from agent_sync_components import receive_role_connections

                            receive_role_connections(stream, data_dir, database, agent, codec)
                        print("LAN role handoff: local database retained", flush=True)
                    else:
                        component_stage = nullcontext()
                        if response.get("components") is True:
                            if codec is None:
                                raise ValueError("Bundle credential codec is unavailable")
                            from agent_sync_components import stage_components

                            component_stage = stage_components(
                                secure, stream, paths, data_dir, agent, codec,
                                include_cron=response.get("cron_components") is True,
                            )
                        with component_stage as install:
                            if response.get("unchanged") is True:
                                if fingerprint is None:
                                    raise ValueError("Invalid unchanged database response")
                                from agent_import import retarget_session_workspaces

                                retarget_session_workspaces(database, workspace, [response["workspace"]])
                                print("LAN SQLite unchanged: rsync skipped (receiver)", flush=True)
                            else:
                                _receive_snapshot(secure, stream, executable, database, workspace, agent, transfer, response)
                            if install is not None:
                                install(_apply_database)
                    applied = True
                    ready = {"ready": transfer}
                    if divergent:
                        ready["divergent"] = True
                    wire.send_json(secure, ready)
                    if tuple(wire.read_json(stream)["receipt"]) != (*proposal, "committed"):
                        raise ValueError("Unexpected ownership receipt")
                    journal.commit(transfer, proposal)
                finally:
                    if not applied:
                        journal.abort(transfer)
        finally:
            http.close()
    return True
