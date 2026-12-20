"""Device-local selection and storage for independent Android agents."""

import json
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


def retire(data_dir, agent_id, *, initial):
    from remote_credentials import store_path

    root = profiles_directory(data_dir)
    deleted = root / "deleted"
    deleted.mkdir(exist_ok=True)
    destination = Path(mkdtemp(prefix=checked_agent_id(agent_id) + "-", dir=deleted))
    # The original config directory also holds device-wide settings.
    profile = root / "initial.json" if initial else profile_directory(data_dir, agent_id)
    credentials = store_path(data_dir, agent_id).parent
    moved = []
    try:
        for source, name in ((profile, "profile"), (credentials, "credentials")):
            if source == profile or source.exists():
                target = destination / name
                source.replace(target)
                moved.append((source, target))
    except Exception:
        for source, target in reversed(moved):
            target.replace(source)
        destination.rmdir()
        raise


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
