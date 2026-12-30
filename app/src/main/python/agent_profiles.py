"""Device-local selection and storage for independent Android agents."""

import json
import shutil
import sqlite3
from contextlib import closing
from pathlib import Path
from tempfile import mkdtemp

from nanobot.utils.file_io import write_text_atomic
from remote_catalog import checked_agent_id


def profiles_directory(data_dir):
    return Path(data_dir) / "agent-profiles"


def profile_directory(data_dir, agent_id):
    return profiles_directory(data_dir) / checked_agent_id(agent_id)


def active_config_dir(data_dir):
    try:
        agent_id = (profiles_directory(data_dir) / "active").read_text(encoding="utf-8").strip()
    except FileNotFoundError:
        return Path(data_dir) / "nanobot"
    return profile_directory(data_dir, agent_id) / "nanobot"


def select(data_dir, agent_id):
    root = profiles_directory(data_dir)
    root.mkdir(exist_ok=True)
    if agent_id is None:
        (root / "active").unlink(missing_ok=True)
    else:
        write_text_atomic(root / "active", checked_agent_id(agent_id) + "\n")


def profile_database(data_dir, agent_id, initial):
    root = profiles_directory(data_dir)
    marker = root / "initial.json" if initial else profile_directory(data_dir, agent_id) / "profile.json"
    record = json.loads(marker.read_text(encoding="utf-8"))
    if record["id"] != agent_id:
        raise ValueError("Database identity does not match the agent profile")
    return Path(record["database"])


def stage_removal(data_dir, agent_id, *, initial, workspace=None):
    from remote_credentials import store_path

    root = profiles_directory(data_dir)
    checked_agent_id(agent_id)
    profile = root / "initial.json" if initial else profile_directory(data_dir, agent_id)
    credentials = store_path(data_dir, agent_id).parent
    sources = [profile, credentials]
    if initial:
        device_files = Path(data_dir).resolve()
        config = device_files / "nanobot"
        database = profile_database(data_dir, agent_id, initial).resolve()
        if not database.is_relative_to(device_files):
            raise ValueError("Assistant database is outside app storage")
        for sqlite in (database, config / "llm_usage.sqlite3", config / "image-dimensions.sqlite3"):
            sources.append(sqlite)
            sources.extend(sqlite.with_name(sqlite.name + suffix) for suffix in ("-wal", "-shm", "-journal"))
        sources.extend(config / name for name in (
            "config.json", "config.json.bak", "webui", "cron", "media", "run",
        ))
        if workspace is not None and workspace.resolve() in {
            device_files / ".nanobot" / "workspace", config / "workspace", device_files / "workspace",
        }:
            sources.append(workspace)
    destination = Path(mkdtemp(prefix=".profile-removal-", dir=root))
    moved = []
    try:
        for index, source in enumerate(sources):
            if source == profile or source.exists() or source.is_symlink():
                target = destination / str(index)
                source.replace(target)
                moved.append((source, target))
    except Exception:
        for source, target in reversed(moved):
            target.replace(source)
        destination.rmdir()
        raise
    return destination


def purge_removal(destination):
    shutil.rmtree(destination)


def remember_database(data_dir, database, config_dir, agent_id):
    root = profiles_directory(data_dir)
    root.mkdir(exist_ok=True)
    location = Path(data_dir) / "nanobot"
    if config_dir == location:
        marker = root / "initial.json"
    else:
        folder = profile_directory(data_dir, agent_id)
        if config_dir != folder / "nanobot":
            raise ValueError("Database identity does not match the agent profile")
        marker = folder / "profile.json"
    write_text_atomic(marker, json.dumps({"id": agent_id, "database": str(database)}) + "\n")


def entries(data_dir):
    root = profiles_directory(data_dir)
    result = {}
    for marker in (root / "initial.json", *sorted(root.glob("AMI-*/profile.json"))):
        if not marker.is_file():
            continue
        record = json.loads(marker.read_text(encoding="utf-8"))
        agent_id = checked_agent_id(record["id"])
        if agent_id in result:
            raise ValueError("Duplicate local agent identity")
        database = Path(record["database"])
        if not database.is_file():
            continue
        with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True, timeout=1)) as db:
            data = dict(db.execute("SELECT key,value FROM alamp_meta WHERE key IN ('ami_uuid', 'agent_name')"))
        if data.get("ami_uuid") != agent_id:
            raise ValueError("Local agent identity changed")
        initial = marker.parent == root
        config = Path(data_dir) / "nanobot" if initial else marker.parent / "nanobot"
        result[agent_id] = (config, data.get("agent_name"), initial)
    return result
