"""Запуск шлюза nanobot 0.5.0 на Android."""

import asyncio
import sys
import os
import json
import threading
import traceback
from uuid import uuid4
from contextlib import contextmanager, nullcontext

# Android's app sandbox can terminate the process on pidfd_open instead of
# returning an error. Select the waitpid-based watcher before asyncio tries
# to detect pidfd support or starts a subprocess.
asyncio.set_child_watcher(asyncio.ThreadedChildWatcher())

# --- Monkey-patch: подменяем sqlite3 на pysqlite3 (с поддержкой load_extension) ---
# Должен быть ДО любого импорта alamp_memory, который импортирует sqlite3
try:
    import pysqlite3
    from pysqlite3 import dbapi2

    # Python 3.12's sqlite3 package imports these from dbapi2 during startup.
    # Chaquopy can load that package while resolving the aliased submodule.
    if sys.version_info[:2] == (3, 12) and not hasattr(dbapi2, "_deprecated_names"):
        dbapi2._deprecated_names = {"version", "version_info"}
        dbapi2._deprecated_version = dbapi2.version
        dbapi2._deprecated_version_info = dbapi2.version_info
    _test_conn = pysqlite3.connect(":memory:")
    try:
        _test_conn.enable_load_extension(True)
    finally:
        _test_conn.close()
        del _test_conn
    sys.modules["sqlite3.dbapi2"] = dbapi2
    sys.modules["sqlite3"] = pysqlite3
except Exception:
    pass  # Если pysqlite3 нет — остаётся стандартный sqlite3
# --- Конец monkey-patch pysqlite3 ---

from user_family import reconcile as reconcile_user_family

# --- Monkey-patch: регистрируем инструменты alamp_memory ---
try:
    from nanobot.agent.tools.registry import ToolRegistry
    from alamp_memory.sql_tool import MemorySqlTool
    from alamp_memory.tool import MemoryRecallTool, MemoryRecallContextTool
    from ssh_exec_tool import SshExecTool, SshListTool
    from ssh_terminal_tool import SshTerminalTool
    from ssh_file_tools import SshEditFileTool, SshListDirTool, SshReadFileTool
    from smb_file_tools import SmbBrowseTool
    from remote_download_tool import RemoteDownloadTool
    from remote_upload_tool import RemoteUploadTool
    from document_file import DocumentFileTool
    from mail_inbox_tool import MailTool
    from http_service_tool import HttpServiceTool
    from connection_tool_visibility import hidden_connection_tools

    _orig_tool_registry_init = ToolRegistry.__init__
    _orig_tool_definitions = ToolRegistry.get_definitions

    def _patched_tool_definitions(self):
        definitions = _orig_tool_definitions(self)
        paths = _gateway_paths
        hidden = hidden_connection_tools(_gateway_device_data, paths[1] if paths else None)
        cached = getattr(self, "_ailamp_filtered_definitions", None)
        if cached is None or cached[0] is not definitions or cached[1] != hidden:
            filtered = [schema for schema in definitions if self._schema_name(schema) not in hidden]
            cached = self._ailamp_filtered_definitions = (definitions, hidden, filtered)
        return cached[2]

    def _patched_tool_registry_init(self, *args, **kwargs):
        _orig_tool_registry_init(self, *args, **kwargs)
        for tool_cls in (
            MemoryRecallTool, MemoryRecallContextTool, MemorySqlTool,
            SshListTool, SshExecTool, SshTerminalTool, SshListDirTool, SshReadFileTool, SshEditFileTool,
            SmbBrowseTool, RemoteDownloadTool, RemoteUploadTool, DocumentFileTool, MailTool, HttpServiceTool,
        ):
            try:
                tool = tool_cls.create(self)
                self.register(tool)
            except Exception as e:
                import traceback as _tb
                log_path = os.environ.get("MEMORY_DB_PATH", "/tmp")
                log_dir = os.path.dirname(log_path)
                err_path = os.path.join(log_dir, f"{tool_cls.__name__}_register_error.log")
                os.makedirs(log_dir, exist_ok=True)
                with open(err_path, "w") as f:
                    f.write(f"{tool_cls.__name__} register failed: {e}\n{_tb.format_exc()}")

    ToolRegistry.__init__ = _patched_tool_registry_init
    ToolRegistry.get_definitions = _patched_tool_definitions
except ImportError:
    pass  # Если нет nanobot или alamp_memory — не страшно
# --- Конец monkey-patch ---

_gateway_lock = threading.Lock()
_android_process_instance = uuid4().hex
_gateway_ready = threading.Event()
_gateway_thread = None
_gateway_stop = None
_gateway_drain = None
_gateway_paths = None
_gateway_device_data = None
_device_identity = None


def webui_port():
    return int(os.environ["ALAMP_WEBUI_PORT"])


def start_gateway(data_dir: str, device_identity: str | None = None) -> str:
    """
    Запускает шлюз nanobot в фоновом потоке.
    """
    global _device_identity
    try:
        with _gateway_lock:
            if _gateway_thread is None or not _gateway_thread.is_alive():
                _device_identity = device_identity
                _run_gateway(data_dir)
        return "ok"
    except Exception as e:
        tb = traceback.format_exc()
        log_path = os.path.join(data_dir, "nanobot", "gateway_error.log")
        os.makedirs(os.path.dirname(log_path), exist_ok=True)
        with open(log_path, "w") as f:
            f.write(f"Error: {e}\n{tb}")
        return f"ERROR: {e}"


def stop_gateway() -> None:
    with _gateway_lock:
        if _gateway_thread is not None and _gateway_thread.is_alive():
            _gateway_stop.set()
            _gateway_thread.join()


def change_runtime_role(data_dir, transition, expected_thread=None):
    from agent_sync_android import _journal, current_agent

    with _gateway_lock:
        thread = _gateway_thread
        if thread is None or not thread.is_alive() or (expected_thread is not None and thread is not expected_thread):
            return False
        agent = current_agent()
        if agent is None:
            return False
        _, changed = _journal(data_dir).runtime_role(agent, _device_identity, transition)
        if changed:
            _gateway_stop.set()
            thread.join()
            _run_gateway(data_dir, check_bootstrap=False)
        return changed


def wait_until_ready(timeout: float) -> bool:
    return _gateway_ready.wait(timeout=timeout)


def _drain_gateway(*, fast_websocket=False) -> None:
    """Ask the gateway loop to stop after it has finished accepted work."""
    from concurrent.futures import Future

    completion = Future()
    _gateway_drain.put((completion, fast_websocket))
    try:
        completion.result(timeout=18)
    except TimeoutError:
        # If the loop already committed to closing admission, wait for that
        # decision instead of reporting failure while shutdown is in progress.
        if not completion.cancel():
            completion.result()
        else:
            raise


@contextmanager
def database_transfer(data_dir, *, include_files=False):
    """Hold the local gateway stopped while a paired SQLite transfer runs."""
    with _gateway_lock:
        paths = _gateway_paths
        if paths is None or _gateway_thread is None or not _gateway_thread.is_alive():
            raise RuntimeError("Gateway is not ready")
        _drain_gateway(fast_websocket=True)
        _gateway_thread.join()
        try:
            yield paths if include_files else paths[:2]
        finally:
            _run_gateway(data_dir, check_bootstrap=False)


def export_agent(data_dir: str, archive_path: str, progress=None, password=None, include_ssh=False, codec=None, *, drain=False, profile_id=None) -> None:
    """Останавливает шлюз на время подготовки снимка агента."""
    from tempfile import TemporaryDirectory
    from pathlib import Path

    from agent_export import snapshot_agent, write_archive
    from agent_profiles import active_config_dir, entries, profile_database
    from nanobot.config.loader import _migrate_config
    from nanobot.config.schema import Config
    from remote_catalog import prepare_catalog
    from remote_credentials import FILENAME
    from shared_connections import portable_connections

    archive = Path(archive_path)
    with TemporaryDirectory(prefix="agent-export-", dir=archive.parent) as directory:
        snapshot = Path(directory)
        with _gateway_lock:
            paths = _gateway_paths
            if paths is None or _gateway_thread is None or not _gateway_thread.is_alive():
                raise RuntimeError("Шлюз ещё не готов")

            restart = True
            if profile_id is not None:
                config_dir, _, initial = entries(data_dir)[profile_id]
                if config_dir != active_config_dir(data_dir):
                    config = config_dir / "config.json"
                    workspace = Config.model_validate(_migrate_config(
                        json.loads(config.read_text(encoding="utf-8")))).workspace_path
                    paths = (workspace, profile_database(data_dir, profile_id, initial),
                             config, config_dir / "alamp_config.json")
                    restart = False
            if progress is not None:
                progress.accept(1)
            if restart:
                if drain:
                    _drain_gateway()
                else:
                    _gateway_stop.set()
                _gateway_thread.join()
            try:
                if progress is not None:
                    progress.accept(2)
                snapshot_agent(snapshot, *paths)
                agent_id = prepare_catalog(paths[1])
                if profile_id is not None and agent_id != profile_id:
                    raise ValueError("Selected assistant changed")
                portable_connections(data_dir, paths[1], agent_id, codec,
                                     target=snapshot / "sessions.sqlite3",
                                     credentials=snapshot / FILENAME if password is not None or include_ssh else None)
            finally:
                if restart:
                    _run_gateway(data_dir, check_bootstrap=False)
        if password is None:
            write_archive(snapshot, archive)
        else:
            from bundle_crypto import encrypted_zip

            with encrypted_zip(archive, password) as output:
                write_archive(snapshot, output)


def import_agent(data_dir: str, archive_path: str, progress=None, password=None, codec=None,
                 preserve_lan_networks=False, source_agent=None, source_device=None, source_epoch=None,
                 *, add_profile=False, expected_profile=None, target_profile=None):
    from pathlib import Path
    from tempfile import TemporaryDirectory

    from cryptography.exceptions import InvalidTag

    from bundle_crypto import MAGIC, decrypt_zip
    from remote_catalog import prepare_catalog
    from remote_credentials import FILENAME, convert_store, initialize_store, store_path, validate_store
    from agent_import import replace_agent, retarget_session_workspaces, unpack_archive, validate_database
    from nanobot.config.loader import _migrate_config
    from nanobot.config.schema import Config
    from nanobot.session.sqlite_store import _SCHEMA_MIGRATIONS

    with TemporaryDirectory(prefix=".agent-import-", dir=data_dir) as directory:
        stage = Path(directory)
        archive = Path(archive_path)
        with archive.open("rb") as source:
            encrypted = source.read(len(MAGIC)) == MAGIC
        if encrypted:
            if password is None:
                return json.dumps({"status": "decryption_failed"}) if add_profile else False
            plaintext = stage / ".decrypted.zip"
            try:
                decrypt_zip(archive, plaintext, password)
            except InvalidTag:
                return json.dumps({"status": "decryption_failed"}) if add_profile else False
            archive = plaintext
        unpack_archive(archive, stage)
        if encrypted:
            archive.unlink()
        has_credentials_store = (stage / FILENAME).is_file()
        config_file = stage / "config.json"
        config = json.loads(config_file.read_text(encoding="utf-8"))
        services = json.loads((stage / "alamp_config.json").read_text(encoding="utf-8"))
        if not isinstance(config, dict) or not isinstance(services, dict):
            raise ValueError("В архивах конфигурации ожидаются JSON-объекты")
        imported_config = Config.model_validate(_migrate_config(json.loads(json.dumps(config))))
        source_workspace = imported_config.agents.defaults.workspace
        if progress is not None:
            progress.accept(5)
        # First-run restoration can finish copying while the background gateway is starting.
        if not _gateway_ready.wait(timeout=30):
            raise RuntimeError("Шлюз ещё не готов")
        validate_database(stage / "sessions.sqlite3", len(_SCHEMA_MIGRATIONS), os.getenv("SQLITE_VEC_SO_PATH"))
        agent_id = prepare_catalog(stage / "sessions.sqlite3", revoke_remote_permissions=True)
        if (expected_profile is not None and agent_id != expected_profile) or (target_profile is not None and agent_id != target_profile):
            raise ValueError("Archive belongs to a different assistant")
        reconcile_user_family(data_dir, database=stage / "sessions.sqlite3")
        if source_agent is not None:
            import re

            if (source_agent != agent_id or not isinstance(source_device, str)
                    or not re.fullmatch(r"[a-f0-9]{64}", source_device)
                    or type(source_epoch) is not int or not 1 <= source_epoch < 2**63 - 1):
                raise ValueError("Bundle does not match the confirmed source role")
        if has_credentials_store:
            staged_credentials = stage / FILENAME
            owner = validate_store(staged_credentials, allow_legacy=True, encoding=2)
            if owner is None:
                staged_credentials.unlink()
                initialize_store(staged_credentials, agent_id)
            else:
                convert_store(staged_credentials, agent_id, codec, exporting=False)

        with _gateway_lock:
            paths = _gateway_paths
            if paths is None or _gateway_thread is None or not _gateway_thread.is_alive():
                raise RuntimeError("Шлюз ещё не готов")
            from agent_profiles import entries
            from agent_sync_android import _identity

            profiles = entries(data_dir)
            if add_profile:
                if agent_id in profiles:
                    return json.dumps({"status": "exists", "id": agent_id})
                _install_new_profile(data_dir, agent_id, stage, source_workspace, has_credentials_store)
                return json.dumps({"status": "added", "id": agent_id})
            restart = True
            if target_profile is not None:
                paths = _profile_paths(data_dir, target_profile)
                restart = paths[1] == _gateway_paths[1]
            elif agent_id != _identity(paths[1]) and (len(profiles) > 1 or paths[2].parent != Path(data_dir) / "nanobot"):
                raise ValueError("Archive belongs to a different local agent profile")
            prepare_transfer_configs(stage, paths, preserve_lan_networks)
            retarget_session_workspaces(
                stage / "sessions.sqlite3", paths[0],
                [source_workspace, *_legacy_workspaces(data_dir)],
            )
            if progress is not None:
                progress.accept(6)
            if restart:
                _gateway_stop.set()
                _gateway_thread.join()
            try:
                credentials_target = store_path(data_dir, agent_id) if has_credentials_store else None
                if credentials_target is not None:
                    credentials_target.parent.mkdir(parents=True, exist_ok=True)
                if source_agent is not None:
                    from agent_sync_android import _journal

                    owner = _journal(data_dir).bootstrap(agent_id, source_device, source_epoch)
                    if owner != (source_device, source_epoch):
                        raise ValueError("Agent already has a different confirmed owner")
                replace_agent(stage, *paths, credentials_store=credentials_target)
            finally:
                if restart:
                    _run_gateway(data_dir, check_bootstrap=False)

    return True


def prepare_transfer_configs(stage, paths, preserve_lan_networks=True):
    from nanobot.config.loader import _migrate_config
    from nanobot.config.schema import Config

    config_file = stage / "config.json"
    services_file = stage / "alamp_config.json"
    local_services = json.loads(paths[3].read_text(encoding="utf-8"))
    services = json.loads(services_file.read_text(encoding="utf-8")) if services_file.is_file() else None
    if config_file.is_file():
        config = json.loads(config_file.read_text(encoding="utf-8"))
        _retarget_import_config(config, paths[0])
        Config.model_validate(_migrate_config(json.loads(json.dumps(config))))
        config_file.write_text(json.dumps(config, ensure_ascii=False, indent=2), encoding="utf-8")
    if services is None:
        return
    if not isinstance(services, dict):
        raise ValueError("Invalid portable settings")
    if "lan_transfer_port" in local_services:
        services["lan_transfer_port"] = local_services["lan_transfer_port"]
    else:
        services.pop("lan_transfer_port", None)
    incoming_profiles = services.get("profiles")
    profiles = dict(incoming_profiles) if isinstance(incoming_profiles, dict) else {}
    local_profiles = local_services.get("profiles")
    local_profiles = local_profiles if isinstance(local_profiles, dict) else {}
    profiles.update(local_profiles)
    profiles["mobile"] = local_profiles.get("mobile", {})
    services["profiles"] = profiles
    if preserve_lan_networks:
        source_preferences = services.get("android_preferences")
        if not isinstance(source_preferences, dict):
            source_preferences = {}
        local_preferences = local_services.get("android_preferences")
        names = []
        for settings in (source_preferences, local_preferences):
            if isinstance(settings, dict) and isinstance(settings.get("home_wifi_ssids"), list):
                names.extend(name for name in settings["home_wifi_ssids"] if isinstance(name, str) and name)
        if names:
            source_preferences["home_wifi_ssids"] = list(dict.fromkeys(names))
            services["android_preferences"] = source_preferences
    (stage / "alamp_config.json").write_text(json.dumps(services, ensure_ascii=False, indent=2),
                                             encoding="utf-8")


def _retarget_import_config(config, workspace) -> None:
    from android_profile_config import normalize_android_profile

    normalize_android_profile(config)
    config.setdefault("agents", {}).setdefault("defaults", {})["workspace"] = str(workspace)
    config.setdefault("channels", {}).setdefault("websocket", {}).pop("port", None)
    gateway = config.setdefault("gateway", {})
    gateway.pop("port", None)
    gateway.pop("health", None)


def _edit_agent_profile_at(workspace, database, config, operation, fields, avatar_action, avatar):
    from agent_profile import edit_profile

    if operation == "save_language" or (operation == "save" and "template_locale" in fields):
        from first_run_setup import personalize

        existing = edit_profile(database, "read", {}, "keep", None)
        fields["user_name"] = existing.get("user_name") or ""
        if operation == "save_language":
            if fields["ami_uuid"] != existing.get("ami_uuid"):
                raise ValueError("The active assistant changed")
            fields["agent_name"] = existing.get("agent_name")
            fields["agent_gender"] = existing.get("agent_gender")
        fields["agent_name"] = fields.get("agent_name") or ""
        return personalize(workspace, database, config, fields, preserve_edits=True,
                           avatar_action=avatar_action, avatar=avatar)
    return edit_profile(database, operation, fields, avatar_action, avatar)


def _profile_paths(data_dir, profile_id):
    from agent_profiles import entries, profile_database
    from nanobot.config.loader import load_config

    config_dir, _, initial = entries(data_dir)[profile_id]
    config = config_dir / "config.json"
    return (load_config(config).workspace_path, profile_database(data_dir, profile_id, initial),
            config, config_dir / "alamp_config.json")


def agent_profile(operation, fields_json="{}", avatar_action="keep", avatar=None, data_dir=None, profile_id=None):
    with _gateway_lock:
        paths = _profile_paths(data_dir, profile_id) if profile_id is not None else _gateway_paths
        if paths is None:
            raise RuntimeError("Agent database is not ready")
        profile = _edit_agent_profile_at(*paths[:3], operation, json.loads(fields_json), avatar_action, avatar)
        picture = profile.pop("agent_avatar", None)
        return json.dumps(profile, ensure_ascii=False), picture


def remote_agent_personalization(data_dir, agent_id, changes, language_fields):
    from agent_profile import edit_profile
    from agent_profiles import entries, profile_database
    from nanobot.config.loader import load_config

    assistant_fields = {"agent_name", "agent_gender", "agent_language"}
    user_fields = {"user_name", "user_gender"}
    with _gateway_lock:
        directory, _, initial = entries(data_dir)[agent_id]
        database = profile_database(data_dir, agent_id, initial)
        profile = edit_profile(database, "read", {}, "keep", None)
        if changes is not None:
            if not changes or changes.keys() - (assistant_fields | user_fields):
                raise ValueError("Unknown personalization fields")
            for name, value in changes.items():
                if value is not None and (not isinstance(value, str) or len(value) > 120):
                    raise ValueError("Invalid personalization field")
                if name.endswith("_gender") and value not in (None, "female", "male"):
                    raise ValueError("Invalid personalization gender")
            if assistant_fields.intersection(changes):
                config = directory / "config.json"
                fields = {name: changes.get(name, profile.get(name)) for name in assistant_fields}
                fields.update(json.loads(str(language_fields(fields["agent_language"]))))
                _edit_agent_profile_at(load_config(config).workspace_path, database, config,
                                       "save", fields, "keep", None)
            if user_fields.intersection(changes):
                edit_profile(database, "save", {k: changes[k] for k in changes.keys() & user_fields}, "keep", None)
            profile = edit_profile(database, "read", {}, "keep", None)
        profile.pop("agent_avatar", None)
        return profile


def remote_agent_operations(data_dir, agent_id, feature, method, values, query, bridge):
    from agent_profiles import active_config_dir, entries
    from nanobot.config.loader import load_config

    with _gateway_lock:
        directory, _, _ = entries(data_dir)[agent_id]
        if feature == "context" and method in {"GET", "PATCH"}:
            if method == "PATCH":
                from model_setup import save_context_window

                if values.keys() != {"tokens"} or type(values["tokens"]) is not int:
                    raise ValueError("Invalid context window")
                save_context_window(data_dir, values["tokens"], directory / "config.json")
            return {"tokens": load_config(directory / "config.json").resolve_preset().context_window_tokens}
        if feature == "voice" and method in {"GET", "PATCH"}:
            bounds = {"tts_speed": (0.3, 3.0), "tts_pitch": (0.5, 2.0)}
            labels = {"tts_engine", "tts_lang", "tts_voice"}
            for name, value in values.items():
                if name in bounds:
                    low, high = bounds[name]
                    valid = type(value) in (int, float) and low <= value <= high
                elif name in labels:
                    valid = value is None or isinstance(value, str) and len(value) <= 256
                else:
                    valid = name == "tts_enabled" and isinstance(value, bool)
                if not valid:
                    raise ValueError("Invalid voice setting")
            return json.loads(str(bridge.profileVoice(str(directory), json.dumps(values) if method == "PATCH" else None)))
        if feature in {"prompts", "system-prompts"} and method in {"GET", "PATCH"}:
            from agent_editor import list_files, read_file, write_file

            workspace = load_config(directory / "config.json").workspace_path
            section = feature.replace("-", "_")
            name = query.get("name")
            if method == "GET":
                return ({"files": list_files(directory, workspace, section)} if name is None
                        else read_file(directory, workspace, section, name))
            if not name or values.keys() != {"revision", "text"} or not all(isinstance(v, str) for v in values.values()):
                raise ValueError("Invalid prompt change")
            return write_file(directory, workspace, section, name, values["revision"], values["text"])
        if feature not in {"models", "permissions"} or method not in {"GET", "PATCH"}:
            raise KeyError(feature)
        config_path = None if directory == active_config_dir(data_dir) else directory / "config.json"
        if feature == "models":
            from connected_models import list_models, set_primary

            if method == "PATCH":
                if values.keys() != {"kind", "id"} or not all(isinstance(v, str) for v in values.values()):
                    raise ValueError("Invalid model selection")
                set_primary(data_dir, values["kind"], values["id"], config_path)
            return json.loads(list_models(data_dir, config_path))
        allowed = {"mail_read", "mail_delete", "mail_send", "access_mode",
                   "http_request", "smb_read", "smb_write"}
        if method == "PATCH":
            if not {"id", "kind"} <= values.keys() or values.keys() - (allowed | {"id", "kind"}):
                raise ValueError("Invalid permission fields")
            result = json.loads(str(bridge.profilePermissions("agent_permissions", json.dumps(values), agent_id)))
            if result.get("status") != "ok":
                raise ValueError("Could not save assistant permissions")
        result = json.loads(str(bridge.profilePermissions("list", "{}", agent_id)))
        if "profiles" not in result:
            raise RuntimeError("Permissions are unavailable")
        rows = []
        for row in result["profiles"]:
            profile = {key: value for key, value in row.items() if key in allowed | {"id", "kind", "name", "group"}}
            if row["kind"] == "mail":
                profile["smtp_configured"] = bool((row.get("settings") or {}).get("smtp_host"))
            rows.append(profile)
        return {"profiles": rows}


def local_model_config_path(data_dir, agent_id):
    return str(_profile_paths(data_dir, agent_id)[2])


def local_profile_operation(data_dir, agent_id, feature, changes, bridge):
    values = {} if changes is None else json.loads(changes)
    return json.dumps(remote_agent_operations(
        data_dir, agent_id, feature, "GET" if changes is None else "PATCH", values, {}, bridge))


def read_agent_speech_settings():
    import sqlite3
    from contextlib import closing

    paths = _gateway_paths
    if paths is None:
        return None
    with closing(sqlite3.connect(paths[1].as_uri() + "?mode=ro", uri=True, timeout=0.2)) as db:
        settings = dict(db.execute("SELECT key,value FROM alamp_meta WHERE key IN ('ami_uuid', 'agent_language', 'agent_name')"))
        return json.dumps(settings)


def active_assistant_name(data_dir):
    import sqlite3
    from contextlib import closing
    from pathlib import Path
    from agent_profiles import active_config_dir, profiles_directory

    selected = active_config_dir(data_dir)
    location = profiles_directory(data_dir) / "initial.json" if selected == Path(data_dir) / "nanobot" else (
        selected.parent / "profile.json"
    )
    if not location.is_file():
        return None
    database = Path(json.loads(location.read_text(encoding="utf-8"))["database"])
    if not database.is_file():
        return None
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True, timeout=0.2)) as db:
        row = db.execute("SELECT value FROM alamp_meta WHERE key = 'agent_name'").fetchone()
    return row[0] if row is not None and isinstance(row[0], str) else None


_profile_rosters = {}


def list_agent_profiles(data_dir, *, cached_during_transition=False):
    from agent_profiles import active_config_dir, entries
    from agent_sync_android import background_role_allowed

    key = str(data_dir)
    if not _gateway_lock.acquire(blocking=not cached_during_transition):
        roster = _profile_rosters.get(key)
        if roster is None:
            raise RuntimeError("Assistant roster is not ready")
        return roster
    try:
        selected = active_config_dir(data_dir)
        ready = _gateway_ready.is_set()
        roster = json.dumps([
            {"id": agent, "name": label, "active": config == selected,
             "running": ready and config == selected and background_role_allowed(data_dir, agent, _device_identity)}
            for agent, (config, label, _) in entries(data_dir).items()
        ], ensure_ascii=False)
        _profile_rosters[key] = roster
        return roster
    finally:
        _gateway_lock.release()


def _allocate_profile(data_dir, agent_id):
    from agent_profiles import profile_directory
    from model_setup import seed_configs
    from nanobot.session.location import SessionLocation

    folder = profile_directory(data_dir, agent_id)
    folder.parent.mkdir(exist_ok=True)
    folder.mkdir()
    try:
        config_dir = folder / "nanobot"
        seed_configs(data_dir, config_dir=config_dir)
        location = SessionLocation(folder / "workspace", sessions_root=config_dir / "sessions")
        return folder, (location.workspace, location.sessions_dir / "sessions.sqlite3",
                        config_dir / "config.json", config_dir / "alamp_config.json")
    except Exception:
        import shutil

        shutil.rmtree(folder)
        raise


def _install_new_profile(data_dir, agent_id, stage, source_workspace, has_credentials):
    import shutil

    from agent_import import replace_agent, retarget_session_workspaces
    from agent_profiles import remember_database
    from remote_credentials import store_path

    folder, paths = _allocate_profile(data_dir, agent_id)
    try:
        prepare_transfer_configs(stage, paths, preserve_lan_networks=False)
        retarget_session_workspaces(stage / "sessions.sqlite3", paths[0], [source_workspace])
        target = store_path(data_dir, agent_id) if has_credentials else None
        replace_agent(stage, *paths, credentials_store=target)
        remember_database(data_dir, paths[1], paths[2].parent, agent_id)
    except Exception:
        shutil.rmtree(folder)
        raise


def create_agent_profile(data_dir, name):
    import shutil
    from uuid import uuid4

    from agent_profiles import remember_database
    from model_setup import _write_config
    from remote_catalog import prepare_catalog
    from sqlite3 import connect
    from contextlib import closing

    name = " ".join(name.split())
    if not name or len(name) > 120:
        raise ValueError("Invalid agent profile name")
    with _gateway_lock:
        if _gateway_paths is None:
            raise RuntimeError("Agent gateway is not ready")
        current = json.loads(_gateway_paths[2].read_text(encoding="utf-8"))
        agent_id = f"AMI-{uuid4()}"
        folder, (workspace, database, config, _) = _allocate_profile(data_dir, agent_id)
        try:
            raw = json.loads(config.read_text(encoding="utf-8"))
            for key in ("providers", "modelPresets", "model_presets"):
                if key in current:
                    raw[key] = current[key]
            defaults = raw["agents"]["defaults"]
            previous = current.get("agents", {}).get("defaults", {})
            for key in ("model", "provider", "modelPreset", "model_preset"):
                if key in previous:
                    defaults[key] = previous[key]
            defaults["botName"] = name
            _retarget_import_config(raw, workspace)
            _write_config(config, raw)
            _seed_database(database, "sessions_template.sqlite3")
            with closing(connect(database)) as db, db:
                db.execute("CREATE TABLE IF NOT EXISTS alamp_meta (key TEXT PRIMARY KEY NOT NULL, value)")
                db.executemany("INSERT OR REPLACE INTO alamp_meta VALUES (?, ?)",
                               (("ami_uuid", agent_id), ("agent_name", name)))
            prepare_catalog(database)
            reconcile_user_family(data_dir, database=database)
            remember_database(data_dir, database, config.parent, agent_id)
            return agent_id
        except Exception:
            shutil.rmtree(folder)
            raise


def switch_agent_profile(data_dir, agent_id):
    with _gateway_lock:
        return _switch_agent_profile_locked(data_dir, agent_id)


def _switch_agent_profile_locked(data_dir, agent_id):
    from agent_profiles import active_config_dir, entries, select

    config_dir, _, initial = entries(data_dir)[agent_id]
    previous = active_config_dir(data_dir)
    if config_dir == previous:
        return True
    if _gateway_paths is None or _gateway_thread is None or not _gateway_thread.is_alive():
        raise RuntimeError("Agent gateway is not ready")
    _drain_gateway(fast_websocket=True)
    _gateway_thread.join()
    try:
        _run_gateway(data_dir, check_bootstrap=False, config_dir=config_dir)
        if not _gateway_ready.wait(20):
            raise RuntimeError("Selected agent gateway failed to start")
        select(data_dir, None if initial else agent_id)
    except Exception:
        _gateway_stop.set()
        if _gateway_thread is not None and _gateway_thread.is_alive():
            _gateway_thread.join()
        _run_gateway(data_dir, check_bootstrap=False, config_dir=previous)
        raise
    return True


def delete_agent_profile(data_dir, agent_id):
    from agent_profiles import active_config_dir, entries, purge_removal, stage_removal

    with _gateway_lock:
        profiles = entries(data_dir)
        config, _, initial = profiles[agent_id]
        if len(profiles) <= 1:
            raise ValueError("The last assistant cannot be removed")
        workspace = _profile_paths(data_dir, agent_id)[0] if initial else None
        switched = config == active_config_dir(data_dir)
        if switched:
            replacement = next(other for other in profiles if other != agent_id)
            _switch_agent_profile_locked(data_dir, replacement)
        try:
            removed = stage_removal(data_dir, agent_id, initial=initial, workspace=workspace)
        except Exception:
            if switched:
                _switch_agent_profile_locked(data_dir, agent_id)
            raise
    purge_removal(removed)
    return switched


def install_agent_voice_pack(system_language):
    from agent_profile import edit_profile
    from voice_pack_store import install

    with _gateway_lock:
        if _gateway_paths is None:
            raise RuntimeError("Agent database is not ready")
        workspace, database = _gateway_paths[:2]
        profile = edit_profile(database, "read", {}, "keep", None)
        packs = _gateway_device_data / "voice-language-packs"
    return install(packs, workspace,
                   profile.get("agent_language") or system_language, profile.get("agent_gender"))


def personalize_first_run(fields_json):
    from first_run_setup import personalize

    with _gateway_lock:
        if _gateway_paths is None:
            raise RuntimeError("Agent database is not ready")
        personalize(*_gateway_paths[:3], json.loads(fields_json))


def read_agent_voice_profile() -> tuple[str | None, bytes | None, str | None]:
    """Read the current agent's name and avatar without modifying its database."""
    import sqlite3
    from contextlib import closing

    paths = _gateway_paths
    if paths is None:
        return None, None, None
    try:
        uri = paths[1].as_uri() + "?mode=ro"
        with closing(sqlite3.connect(uri, uri=True, timeout=0.2)) as db:
            profile = dict(db.execute("""
                SELECT key, CASE
                    WHEN key IN ('agent_name', 'user_name') AND typeof(value) = 'text' THEN substr(value, 1, 120)
                    WHEN key = 'agent_avatar' AND typeof(value) = 'blob'
                         AND length(value) BETWEEN 1 AND 1048576 THEN value
                END
                FROM alamp_meta WHERE key IN ('agent_name', 'agent_avatar', 'user_name')
            """))
        def label(key):
            return " ".join((profile.get(key) or "").split()).rstrip(":").rstrip() or None

        return label("agent_name"), profile.get("agent_avatar"), label("user_name")
    except sqlite3.Error:
        return None, None, None


def agent_editor(data_dir: str, section: str, operation: str, name="", revision="", text="", profile_id=None) -> str:
    from agent_editor import list_files, read_file, write_file

    from agent_profiles import active_config_dir, entries

    with _gateway_lock:
        try:
            if profile_id is None:
                config_dir = active_config_dir(data_dir)
                workspace = _gateway_paths[0] if _gateway_paths is not None else None
            else:
                config_dir = entries(data_dir)[profile_id][0]
                workspace = None if section == "configs" else _profile_paths(data_dir, profile_id)[0]
            if operation == "list":
                result = {"files": list_files(config_dir, workspace, section)}
            elif operation == "read":
                result = read_file(config_dir, workspace, section, name)
            elif operation in ("save", "revert"):
                result = write_file(
                    config_dir, workspace, section, name, revision, text if operation == "save" else None,
                )
            else:
                raise ValueError("Неизвестная операция редактора.")
        except ValueError as error:
            result = {"error": str(error)}
        return json.dumps(result, ensure_ascii=False)


def restart_gateway(data_dir: str, profile_id=None) -> None:
    from agent_profiles import active_config_dir, entries

    with _gateway_lock:
        if profile_id is not None and entries(data_dir)[profile_id][0] != active_config_dir(data_dir):
            raise RuntimeError("The requested assistant is no longer active")
        if _gateway_thread is not None and _gateway_thread.is_alive():
            if _gateway_paths is None:
                raise RuntimeError("Шлюз ещё запускается")
            _gateway_stop.set()
            _gateway_thread.join()
        _run_gateway(data_dir, check_bootstrap=False)


def _legacy_workspaces(data_dir: str):
    from pathlib import Path

    old_files = Path(data_dir).parent.with_name("com.alamp.app") / "files"
    roots = {old_files}
    if old_files == Path("/data/data/com.alamp.app/files"):
        roots.add(Path("/data/user/0/com.alamp.app/files"))
    elif old_files == Path("/data/user/0/com.alamp.app/files"):
        roots.add(Path("/data/data/com.alamp.app/files"))
    return [root / ".nanobot" / "workspace" for root in roots]


def _extract_vec_so(data_dir: str) -> str | None:
    """Извлекает vec0.so из assets в приватную директорию приложения."""
    try:
        from com.chaquo.python import Python as ChaquopyPython
        platform = ChaquopyPython.getPlatform()
        app = platform.getApplication()
        assets = app.getAssets()

        # A 64-bit Android system can run the ARMv7 APK in a 32-bit process.
        abi = "arm64-v8a" if sys.maxsize > 2**32 else "armeabi-v7a"
        vec_dir = os.path.join(data_dir, "sqlite-vec", abi)
        os.makedirs(vec_dir, exist_ok=True)
        vec_path = os.path.join(vec_dir, "vec0.so")

        if not os.path.exists(vec_path):
            src = assets.open(f"sqlite-vec/{abi}/vec0.so")
            try:
                dst = open(vec_path, "wb")
                try:
                    buf = bytearray(8192)
                    while True:
                        n = src.read(buf)
                        if n <= 0:
                            break
                        dst.write(buf[:n])
                finally:
                    dst.close()
            finally:
                src.close()
            os.chmod(vec_path, 0o755)

        os.environ["SQLITE_VEC_SO_PATH"] = vec_path
        return vec_path
    except Exception as e:
        log_path = os.path.join(data_dir, "nanobot", "vec_extract_error.log")
        os.makedirs(os.path.dirname(log_path), exist_ok=True)
        with open(log_path, "w") as f:
            f.write(f"vec extract failed: {e}\n{traceback.format_exc()}")
        return None



def _seed_database(database, template):
    """Install a packaged database if it has no local copy yet."""
    from tempfile import NamedTemporaryFile
    from com.chaquo.python import Python as ChaquopyPython

    if database.exists() or database.is_symlink():
        return
    assets = ChaquopyPython.getPlatform().getApplication().getAssets()
    temporary_path = None
    try:
        with NamedTemporaryFile(dir=database.parent, prefix=".database-template-", delete=False) as output:
            temporary_path = output.name
            source = assets.open(template)
            try:
                buffer = bytearray(65536)
                while (length := source.read(buffer)) > 0:
                    output.write(buffer[:length])
            finally:
                source.close()
            output.flush()
            os.fsync(output.fileno())
        if not database.exists() and not database.is_symlink():
            os.replace(temporary_path, database)
            temporary_path = None
    finally:
        if temporary_path is not None:
            os.unlink(temporary_path)


def _run_gateway(data_dir: str, *, check_bootstrap: bool = True, config_dir=None):
    """Создаёт конфиг и запускает шлюз."""
    global _gateway_thread, _gateway_stop, _gateway_paths, _gateway_drain, _gateway_device_data
    from pathlib import Path

    os.environ["ALAMP_MANAGED_UPDATES"] = "1"
    web_port = webui_port()
    health_port = int(os.environ["ALAMP_HEALTH_PORT"])
    boot_count = os.environ.get("ALAMP_ANDROID_BOOT_COUNT") or None
    from queue import SimpleQueue

    stop = threading.Event()
    drain_requests = SimpleQueue()
    _gateway_stop = stop
    _gateway_drain = drain_requests
    _gateway_paths = None
    _gateway_device_data = Path(data_dir)
    _gateway_ready.clear()

    from agent_profiles import active_config_dir, remember_database

    config_dir = active_config_dir(data_dir) if config_dir is None else config_dir
    nanobot_dir = str(config_dir)
    config_path = os.path.join(nanobot_dir, "config.json")

    # Создаём директории
    os.makedirs(nanobot_dir, exist_ok=True)

    _extract_vec_so(data_dir)

    from android_ddgs import configure as configure_ddgs
    from model_setup import configure_android_tls, seed_configs

    configure_ddgs()

    configure_android_tls(data_dir)
    seed_configs(data_dir, config_dir=config_dir)
    services_path = os.path.join(nanobot_dir, "alamp_config.json")

    # Запускаем шлюз в фоновом потоке
    def run():
        global _gateway_paths
        import traceback as _tb
        try:
            from pathlib import Path
            from agent_import import retarget_session_workspaces
            from android_profile_config import normalize_android_profile
            from agent_sync_android import background_role_allowed, idle_compaction_policy
            from remote_catalog import prepare_catalog
            from remote_credentials import TEMPLATE, bind_store, store_path
            from nanobot.config.loader import load_config, set_config_path
            from nanobot.cli import gateway_runtime
            from nanobot.gateway.runtime import GatewayInstance
            from nanobot.session.location import SessionLocation
            from nanobot.session.sqlite_store import SqliteSessionStore
            from nanobot.utils.file_io import write_text_atomic

            # Устанавливаем _current_config_path, чтобы load_provider_snapshot()
            # находил наш конфиг, а не создавал пустой Config() с model по умолчанию
            profile_config_path = Path(config_path)
            set_config_path(profile_config_path)
            raw_config = json.loads(profile_config_path.read_text(encoding="utf-8"))
            before = json.dumps(raw_config, ensure_ascii=False)
            normalize_android_profile(raw_config)
            if json.dumps(raw_config, ensure_ascii=False) != before:
                write_text_atomic(profile_config_path, json.dumps(raw_config, ensure_ascii=False, indent=2) + "\n")

            config_obj = load_config(profile_config_path)
            websocket = getattr(config_obj.channels, "websocket", None)
            if isinstance(websocket, dict):
                websocket["port"] = web_port
            config_obj.gateway.port = health_port
            # SessionManager использует тот же workspace и тот же алгоритм выбора каталога.
            location = SessionLocation(config_obj.workspace_path)
            memory_db_path = SqliteSessionStore(location.sessions_dir).path
            _seed_database(memory_db_path, "sessions_template.sqlite3")
            agent_id = prepare_catalog(memory_db_path)
            reconcile_user_family(data_dir, database=memory_db_path)
            remember_database(data_dir, memory_db_path, config_dir, agent_id)
            can_compact = idle_compaction_policy(data_dir, agent_id, _device_identity)
            is_background_owner = background_role_allowed(data_dir, agent_id, _device_identity)
            credentials = store_path(data_dir, agent_id)
            credentials.parent.mkdir(parents=True, exist_ok=True)
            _seed_database(credentials, TEMPLATE)
            bind_store(credentials, agent_id)
            repaired_scopes = retarget_session_workspaces(
                memory_db_path, location.workspace, _legacy_workspaces(data_dir),
            )
            os.environ["MEMORY_DB_PATH"] = str(memory_db_path)
            os.environ["ALAMP_CONFIG_PATH"] = services_path
            # Создаём GatewayInstance с правильным config_path
            instance = GatewayInstance.resolve(config_path=config_path)

            # Дополнительная проверка перед запуском
            _test_log = os.path.join(nanobot_dir, "pre_gateway_test.log")
            with open(_test_log, "w") as _f:
                _f.write(f"config type: {type(config_obj)}\n")
                _f.write(f"memory database: {memory_db_path}\n")
                _f.write(f"repaired legacy session workspaces: {repaired_scopes}\n")
                _f.write(f"model_presets keys: {list(config_obj.model_presets.keys())}\n")
                _f.write(f"defaults.model_preset: {config_obj.agents.defaults.model_preset}\n")
                _f.write(f"defaults.model: {config_obj.agents.defaults.model}\n")
                try:
                    r = config_obj.resolve_preset()
                    _f.write(f"resolve_preset(): model={r.model}, provider={r.provider}\n")
                except Exception as e:
                    _f.write(f"resolve_preset() failed: {e}\n")
                    import traceback as _tb2
                    _f.write(_tb2.format_exc())

            from contextlib import ExitStack
            from threading import Thread, current_thread
            from queue import Empty
            from nanobot.runtime_admission import RuntimeBusyError, RuntimeMaintenanceError
            from nanobot.channels.websocket.runtime import WebSocketChannel

            runtime_class = gateway_runtime.GatewayRuntime
            agent_class = gateway_runtime.AgentLoop
            shutdown_gate = ExitStack()
            agent = None
            shorten_websocket_close = False
            close_websocket_server = WebSocketChannel._close_server

            async def close_android_websocket_server(channel, server, socket_path, bridge):
                if shorten_websocket_close:
                    for connection in server.connections:
                        timeout = connection.close_timeout
                        connection.close_timeout = 1.0 if timeout is None else min(1.0, timeout)
                await close_websocket_server(channel, server, socket_path, bridge)

            class AndroidAgentLoop(agent_class):
                @classmethod
                def from_config(cls, *args, **kwargs):
                    nonlocal agent
                    agent = super().from_config(*args, **kwargs)
                    return agent

                def _idle_compact_check_due(self, now):
                    return is_background_owner and can_compact() and super()._idle_compact_check_due(now)

            class AndroidGatewayRuntime(runtime_class):
                def _read_state(self):
                    state = super()._read_state()
                    if not state:
                        return state
                    recorded_boot = state.get("android_boot_count")
                    if boot_count is not None and recorded_boot is not None and recorded_boot != boot_count:
                        return None
                    # Android runs the embedded gateway and foreground service in one
                    # app process. A record from a previous process cannot own this
                    # gateway, even when Android has reused its PID.
                    instance = state.get("android_process_instance")
                    if instance is not None and instance != _android_process_instance:
                        return None
                    pid = state.get("pid")
                    if pid is not None and pid != os.getpid():
                        return None
                    return state

                def _write_state(self, payload):
                    payload = {**payload, "android_process_instance": _android_process_instance}
                    if boot_count is not None:
                        payload["android_boot_count"] = boot_count
                    super()._write_state(payload)

                async def wait_for_shutdown_request(self, shutdown_event):
                    from alamp_memory.vectorize import index_in_background

                    index_task = asyncio.create_task(index_in_background(str(memory_db_path)))
                    try:
                        await self.wait_for_android_shutdown(shutdown_event)
                    finally:
                        index_task.cancel()
                        await asyncio.gather(index_task, return_exceptions=True)

                async def wait_for_android_shutdown(self, shutdown_event):
                    global _gateway_paths
                    nonlocal shorten_websocket_close
                    _gateway_paths = (location.workspace, memory_db_path, Path(config_path), Path(services_path))
                    _gateway_ready.set()
                    loop = asyncio.get_running_loop()
                    request = None
                    deadline = 0.0
                    while not stop.is_set():
                        if request is None:
                            try:
                                request, fast_websocket = drain_requests.get_nowait()
                                deadline = loop.time() + 15
                            except Empty:
                                pass
                        if request is not None:
                            if request.cancelled():
                                request = None
                            else:
                                try:
                                    with ExitStack() as gate:
                                        gate.enter_context(agent.maintenance())
                                        if request.set_running_or_notify_cancel():
                                            shutdown_gate.enter_context(gate.pop_all())
                                            shorten_websocket_close = fast_websocket
                                            shutdown_event.set()
                                            request.set_result(None)
                                            return
                                        request = None
                                except (RuntimeBusyError, RuntimeMaintenanceError):
                                    if loop.time() >= deadline:
                                        if request.set_running_or_notify_cancel():
                                            request.set_exception(RuntimeError(
                                                "Gateway is busy with an active task"
                                            ))
                                        request = None
                        await asyncio.sleep(0.2)
                    shutdown_event.set()

            # Шлюз запущен в потоке Android. Запрашиваем остановку внутри его event loop.
            gateway_runtime.GatewayRuntime = AndroidGatewayRuntime
            gateway_runtime.AgentLoop = AndroidAgentLoop
            WebSocketChannel._close_server = close_android_websocket_server
            try:
                role_context = nullcontext()
                if not is_background_owner:
                    from agent_background_role import passive_runtime
                    from nanobot.channels.manager import ChannelManager
                    from nanobot.cron.service import CronService

                    role_context = passive_runtime(ChannelManager, CronService, gateway_runtime)
                    print("LAN role: external channels and cron paused on this device", flush=True)
                with ExitStack() as patches:
                    patches.enter_context(role_context)
                    if is_background_owner:
                        try:
                            from nanobot.channels.telegram.runtime import TelegramChannel
                            from telegram.error import Conflict
                        except ImportError:
                            pass
                        else:
                            original_poll_error = TelegramChannel._on_polling_error
                            gateway_thread = current_thread()
                            conflict_reported = False

                            def on_poll_error(channel, error):
                                nonlocal conflict_reported
                                original_poll_error(channel, error)
                                if (not conflict_reported and isinstance(error, Conflict)
                                        and "terminated by other getupdates request" in str(error).lower()):
                                    from agent_sync_android import _journal

                                    if _journal(data_dir).runtime_role(agent_id, _device_identity)[0] == "master":
                                        conflict_reported = True
                                        Thread(target=change_runtime_role,
                                               args=(data_dir, "conflict", gateway_thread), daemon=True).start()

                            patches.callback(setattr, TelegramChannel, "_on_polling_error", original_poll_error)
                            TelegramChannel._on_polling_error = on_poll_error

                    gateway_runtime._run_gateway(
                        config_obj, port=health_port, webui_port=web_port, gateway_instance=instance,
                        unconfigured_provider_error=(
                            "Connect a model in AI-Lamp." if not config_obj.agents.defaults.model.strip()
                            and not config_obj.agents.defaults.model_preset else None
                        ),
                    )
            finally:
                shutdown_gate.close()
                WebSocketChannel._close_server = close_websocket_server
                gateway_runtime.AgentLoop = agent_class
                gateway_runtime.GatewayRuntime = runtime_class
                _gateway_paths = None
                _gateway_ready.clear()

        except Exception as e:
            tb = _tb.format_exc()
            log_path = os.path.join(nanobot_dir, "gateway_error.log")
            with open(log_path, "w") as f:
                f.write(f"Runtime Error: {e}\n{tb}")

    _gateway_thread = threading.Thread(target=run, daemon=True)
    _gateway_thread.start()
    if not check_bootstrap:
        return

    # Ждём запуска и проверяем bootstrap
    import time
    time.sleep(3)
    try:
        import urllib.request
        import json as _json
        req = urllib.request.Request(f"http://localhost:{web_port}/webui/bootstrap")
        resp = urllib.request.urlopen(req, timeout=5)
        bootstrap = _json.loads(resp.read())
        log_path = os.path.join(nanobot_dir, "bootstrap_check.log")
        with open(log_path, "w") as f:
            f.write(_json.dumps(bootstrap, indent=2))
    except Exception as e:
        log_path = os.path.join(nanobot_dir, "bootstrap_check.log")
        with open(log_path, "w") as f:
            f.write(f"Bootstrap check failed: {e}")


def warm_voice_turn(chat_id: str | None, language: str) -> bool | None:
    from voice_intro import warm

    with _gateway_lock:
        paths = _gateway_paths
        data_dir = _gateway_device_data
    if paths is None:
        return None
    return warm(paths[0], paths[1], chat_id, language, data_dir / "voice-weights")


def prepare_voice_turn(message: str, language: str, chat_id: str | None = None) -> str:
    from voice_intro import prepare_turn

    with _gateway_lock:
        paths = _gateway_paths
    result = prepare_turn(paths[0], paths[1], chat_id, message, language) if paths else None
    return json.dumps(result, ensure_ascii=False)


def complete_voice_turn(chat_id: str, new_chat: bool, message: str, reply: str,
                        spoken: str, language: str) -> None:
    from voice_intro import complete_turn

    with _gateway_lock:
        paths = _gateway_paths
    if paths is not None:
        complete_turn(paths[0], paths[1], chat_id, new_chat, message, reply, spoken, language)
