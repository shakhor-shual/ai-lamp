import json
import os
import shutil
from contextlib import suppress
from copy import deepcopy
from pathlib import Path
from tempfile import NamedTemporaryFile


def app_paths() -> tuple[Path, Path]:
    if profile := os.environ.get("ALAMP_PROFILE_DIR"):
        root = Path(profile).expanduser().resolve()
        return root / "config", root / "data"
    if os.name == "nt":
        config = Path(os.environ.get("APPDATA") or Path.home() / "AppData/Roaming")
        data = Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData/Local")
        return config / "AI-Lamp", data / "AI-Lamp"
    config_dir = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
    data_dir = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share")
    return config_dir / "ai-lamp", data_dir / "ai-lamp"


def _write_config(path: Path, config: dict) -> None:
    temporary = None
    try:
        with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as output:
            temporary = Path(output.name)
            json.dump(config, output, ensure_ascii=False, indent=2)
            output.write("\n")
        temporary.replace(path)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def read_config(path: Path) -> dict:
    value = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(value, dict):
        raise ValueError(f"{path.name}: ожидается JSON-объект.")
    return value


def mcp_servers(config: dict) -> dict:
    tools = config.get("tools") or {}
    return tools.get("mcp_servers") or tools.get("mcpServers") or {}


def retarget_android_mcp(config: dict, config_dir: Path) -> bool:
    changed = False
    root = config_dir / "mcp"
    for server in mcp_servers(config).values():
        cwd = server.get("cwd")
        if not isinstance(cwd, str):
            continue
        parts = Path(cwd).parts
        if (
            len(parts) < 8 or parts[:3] != ("/", "data", "user")
            or not parts[3].isdigit()
            or parts[4:8] != ("com.ailamp.app", "files", "nanobot", "mcp")
            or ".." in parts
        ):
            continue
        target = root.joinpath(*parts[8:])
        if not target.resolve().is_relative_to(root.resolve()):
            continue
        target.mkdir(parents=True, exist_ok=True, mode=0o700)
        server["cwd"] = str(target)
        changed = True
    return changed


def prepare_config(config_dir: Path, data_dir: Path) -> tuple[Path, int, int]:
    config_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    workspace = data_dir / "workspace"
    workspace.mkdir(parents=True, exist_ok=True)
    path = config_dir / "config.json"
    if not path.exists():
        defaults = {
            "agents": {"defaults": {"workspace": str(workspace), "model": ""}},
            "channels": {"websocket": {
                "enabled": True,
                "host": "127.0.0.1",
                "websocketRequiresToken": False,
            }},
            "gateway": {"host": "127.0.0.1"},
            "tools": {"exec": {"enable": False}},
        }
        _write_config(path, defaults)
    config = read_config(path)
    gateway = config["gateway"]
    web = config["channels"]["websocket"]
    if gateway.get("host", "127.0.0.1") != "127.0.0.1" or web.get("host", "127.0.0.1") != "127.0.0.1":
        raise ValueError("Для Gateway и WebUI укажите адрес 127.0.0.1.")
    if not web.get("enabled"):
        raise ValueError("В конфиге AI-Lamp должен быть включён канал websocket.")
    template_path = Path(__file__).resolve().parents[2] / "app/src/main/assets/alamp_config_template.json"
    template = read_config(template_path)
    settings_path = config_dir / "alamp_config.json"
    previous_settings = read_config(settings_path) if settings_path.exists() else {}
    settings = deepcopy(previous_settings)
    settings.setdefault("embedding_services", template["embedding_services"])
    profiles = settings.setdefault("profiles", {})
    profile = profiles.setdefault("desktop", {})
    profiles.setdefault("mobile", template["profiles"]["mobile"])
    settings.setdefault("lan_transfer_port", template["lan_transfer_port"])
    for key, section in (("webui_port", web), ("health_port", gateway)):
        legacy = section.get("port")
        profile.setdefault(key, legacy if type(legacy) is int else template["profiles"]["desktop"][key])

    def port(key: str) -> int:
        override = os.environ.get(f"ALAMP_{key.upper()}")
        value = int(override) if override is not None else profile[key]
        if type(value) is not int or not 1024 <= value <= 65535:
            raise ValueError(f"{key}: укажите целое число от 1024 до 65535.")
        return value

    ports = (port("webui_port"), port("health_port"))
    if ports[0] == ports[1]:
        raise ValueError("Для WebUI и Gateway нужны разные порты.")
    if settings != previous_settings:
        _write_config(settings_path, settings)
    changed = retarget_android_mcp(config, config_dir)
    if changed or "port" in web or "port" in gateway:
        web.pop("port", None)
        gateway.pop("port", None)
        _write_config(path, config)
    return path, *ports


def session_paths(config_path: Path) -> tuple[Path, Path]:
    from nanobot.config.loader import load_config, set_config_path
    from nanobot.session.location import SessionLocation
    from nanobot.session.sqlite_store import SqliteSessionStore

    set_config_path(config_path)
    config = load_config(config_path)
    location = SessionLocation(config.workspace_path)
    return location.workspace, SqliteSessionStore(location.sessions_dir).path


def seed_sessions(config_path: Path) -> None:
    _, database = session_paths(config_path)
    if database.exists() or database.is_symlink():
        return

    template = (
        Path(__file__).resolve().parents[2]
        / "app/src/main/assets/sessions_template.sqlite3"
    )
    temporary_path = None
    try:
        with template.open("rb") as source, NamedTemporaryFile(
            dir=database.parent, prefix=".sessions-template-", delete=False
        ) as output:
            temporary_path = Path(output.name)
            shutil.copyfileobj(source, output)
            output.flush()
            os.fsync(output.fileno())
        # Publish only if another process has not created a database meanwhile.
        with suppress(FileExistsError):
            database.hardlink_to(temporary_path)
    finally:
        if temporary_path is not None:
            temporary_path.unlink()
