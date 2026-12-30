"""Synchronize the portable files that accompany the agent session database."""

import hashlib
import os
import re
import shutil
import sqlite3
import tempfile
from contextlib import closing, contextmanager
from pathlib import Path

import agent_sync_wire as wire
from agent_export import portable_files
from agent_import import _allowed, install_files
from remote_credentials import FILENAME, convert_store, store_path, validate_store
from shared_connections import portable_connections


_CONFIGS = {"config.json", "alamp_config.json"}
_CRON_FILES = {"workspace/cron/jobs.json", "workspace/cron/action.jsonl"}
_CONNECTIONS_LIMIT = 16 * 1024 * 1024


def send_role_connections(secure, data_dir, database, agent, codec, cache_dir):
    from remote_catalog import prepare_catalog

    with tempfile.TemporaryDirectory(prefix="lan-connections-", dir=cache_dir) as directory:
        catalog = Path(directory) / "connections.sqlite3"
        credentials = Path(directory) / FILENAME
        catalog.touch()
        prepare_catalog(catalog, assign_identity=False)
        with closing(sqlite3.connect(catalog)) as db, db:
            db.execute("INSERT INTO alamp_meta VALUES ('ami_uuid',?)", (agent,))
        portable_connections(data_dir, database, agent, codec, target=catalog, credentials=credentials)
        wire.send_database(secure, catalog)
        wire.send_database(secure, credentials)


def receive_role_connections(stream, data_dir, database, agent, codec):
    from shared_connections import merge_portable_connections

    with tempfile.TemporaryDirectory(prefix=".agent-connections-", dir=data_dir) as directory:
        catalog = Path(directory) / "connections.sqlite3"
        credentials = Path(directory) / FILENAME
        for path in (catalog, credentials):
            wire.receive_database(stream, path, min(_CONNECTIONS_LIMIT, shutil.disk_usage(path.parent).free))
        merge_portable_connections(data_dir, database, agent, codec, catalog, credentials)


def _file_info(path):
    with path.open("rb") as handle:
        return {"sha256": hashlib.file_digest(handle, "sha256").hexdigest(),
                "size": os.fstat(handle.fileno()).st_size}


def _credential_fingerprint(path):
    digest = hashlib.sha256()
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as db:
        for identifier, value in db.execute(
            "SELECT credential_id, encrypted_value FROM remote_credentials ORDER BY credential_id"
        ):
            for item in (identifier.encode(), value):
                digest.update(len(item).to_bytes(8, "big"))
                digest.update(item)
    return digest.hexdigest()


def _credential_snapshot(data_dir, database, agent, codec, path):
    portable_connections(data_dir, database, agent, codec, credentials=path)
    return _credential_fingerprint(path)


def _paths(paths, include_cron):
    workspace, _, config, settings = paths
    files = dict(portable_files(workspace, config, settings))
    if include_cron:
        for name in _CRON_FILES:
            path = workspace / Path(name).relative_to("workspace")
            if path.is_file() and not path.is_symlink() and path.resolve().is_relative_to(workspace.resolve()):
                files[name] = path
    return files


def _manifest(stream, include_cron):
    count = wire.read_json(stream)["components"]
    if type(count) is not int or not 3 <= count <= 100_000:
        raise ValueError("Invalid number of bundle components")
    result = {}
    for _ in range(count):
        entry = wire.read_json(stream)
        name = entry["name"]
        if (not isinstance(name, str) or name in result or name == "sessions.sqlite3"
                or not (_allowed(name) or (include_cron and name in _CRON_FILES))):
            raise ValueError("Invalid bundle component path")
        if (type(entry["size"]) is not int or entry["size"] < 0
                or not re.fullmatch(r"[a-f0-9]{64}", entry["sha256"])):
            raise ValueError("Invalid bundle component fingerprint")
        result[name] = entry
    if not _CONFIGS | {FILENAME} <= result.keys():
        raise ValueError("Incomplete bundle manifest")
    return result


def send_components(secure, stream, paths, data_dir, agent, codec, cache_dir, *, include_cron=False):
    with tempfile.TemporaryDirectory(prefix="lan-components-", dir=cache_dir) as directory:
        credentials = Path(directory) / FILENAME
        fingerprint = _credential_snapshot(data_dir, paths[1], agent, codec, credentials)
        sources = _paths(paths, include_cron)
        sources[FILENAME] = credentials
        wire.send_json(secure, {"components": len(sources)})
        for name, path in sorted(sources.items()):
            info = _file_info(path)
            if name == FILENAME:
                info["credentials_fingerprint"] = fingerprint
            wire.send_json(secure, {"name": name, **info})
        count = wire.read_json(stream)["needed"]
        if type(count) is not int or not 0 <= count <= len(sources):
            raise ValueError("Invalid number of requested components")
        requested = set()
        for _ in range(count):
            name = wire.read_json(stream)["name"]
            if name not in sources or name in requested:
                raise ValueError("Invalid requested bundle component")
            requested.add(name)
        for name in sorted(requested):
            wire.send_file(secure, sources[name])
        print(f"LAN bundle: sent {len(requested)} of {len(sources)} components", flush=True)


def _matches(local, name, entry, credentials_fingerprint):
    if name == FILENAME:
        return entry.get("credentials_fingerprint") == credentials_fingerprint
    return name in local and _file_info(local[name]) == {
        "size": entry["size"], "sha256": entry["sha256"],
    }


@contextmanager
def stage_components(secure, stream, paths, data_dir, agent, codec, *, include_cron=False):
    from start_gateway import prepare_transfer_configs

    manifest = _manifest(stream, include_cron)
    local = _paths(paths, include_cron)
    workspace, _, config, settings = paths
    with tempfile.TemporaryDirectory(prefix=".agent-components-", dir=data_dir) as directory:
        stage = Path(directory)
        probe = stage / ".credentials-probe.sqlite3"
        fingerprint = _credential_snapshot(data_dir, paths[1], agent, codec, probe)
        probe.unlink()
        needed = sorted(name for name, entry in manifest.items() if not _matches(local, name, entry, fingerprint))
        if sum(manifest[name]["size"] for name in needed) > shutil.disk_usage(stage).free:
            raise OSError("Insufficient space for bundle components")
        wire.send_json(secure, {"needed": len(needed)})
        for name in needed:
            wire.send_json(secure, {"name": name})
        for name in needed:
            path = stage / name
            path.parent.mkdir(parents=True, exist_ok=True)
            entry = manifest[name]
            wire.receive_file(stream, path, entry["size"])
            if _file_info(path)["sha256"] != entry["sha256"]:
                raise ValueError("Bundle component checksum mismatch")
        if any(name in _CONFIGS for name in needed):
            prepare_transfer_configs(stage, paths)
        credential_copy = stage / FILENAME
        if credential_copy.is_file():
            if validate_store(credential_copy, encoding=2) != agent:
                raise ValueError("Credential store belongs to another agent")
            convert_store(credential_copy, agent, codec, exporting=False)
        removed = local.keys() - manifest.keys()
        moves = [(None, local[name]) for name in sorted(removed)]
        targets = {"config.json": config, "alamp_config.json": settings}
        for name in needed:
            if name == FILENAME:
                continue
            target = targets.get(name)
            if target is None:
                target = workspace / Path(name).relative_to("workspace")
                if not target.parent.resolve().is_relative_to(workspace.resolve()):
                    raise ValueError("Bundle component points outside the workspace")
            moves.append((stage / name, target))
            if name in _CONFIGS:
                moves.append((None, target.with_name(target.name + ".bak")))

        def install(apply_database):
            def apply_credentials():
                if credential_copy.is_file():
                    target = store_path(data_dir, agent)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    if target.is_file():
                        apply_database(credential_copy, target)
                    else:
                        credential_copy.replace(target)
                    with closing(sqlite3.connect(paths[1])) as db, db:
                        db.execute("DELETE FROM alamp_meta WHERE key='shared_remote_catalog_id'")
            install_files(stage, moves, after_install=apply_credentials)
            print(f"LAN bundle: applied {len(needed)} components, removed {len(removed)}", flush=True)

        yield install
