"""Import the portable Android AI-Lamp archive into the desktop instance."""

import os
import sys
from contextlib import contextmanager
from pathlib import Path
from tempfile import NamedTemporaryFile, TemporaryDirectory
from threading import Lock

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from nanobot.config.loader import _migrate_config
from nanobot.config.schema import Config
from nanobot.session.sqlite_store import _SCHEMA_MIGRATIONS
from sqlite_vec import loadable_path

from .paths import _write_config, read_config, retarget_android_mcp, session_paths

# The portable archive implementation is shared with the Android build.
sys.path.append(str(Path(__file__).resolve().parents[2] / "app/src/main/python"))
from agent_import import replace_agent, retarget_session_workspaces, unpack_archive, validate_database
from agent_export import snapshot_agent, snapshot_database, write_archive
from bundle_crypto import MAGIC, decrypt_zip, encrypted_zip
from remote_catalog import prepare_catalog
from remote_credentials import FILENAME, convert_store, validate_store


_agent_files = Lock()


def write_private_file(path: Path, data: bytes) -> None:
    temporary = None
    try:
        with NamedTemporaryFile(dir=path.parent, delete=False) as output:
            temporary = Path(output.name)
            output.write(data)
        try:
            path.hardlink_to(temporary)
        except FileExistsError:
            pass
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


class CredentialCodec:
    def __init__(self, path: Path):
        if not path.exists():
            write_private_file(path, AESGCM.generate_key(bit_length=256))
        self.cipher = AESGCM(path.read_bytes())

    def seal(self, value, binding):
        nonce = os.urandom(12)
        return nonce + self.cipher.encrypt(nonce, value, binding.encode())

    def open(self, value, binding):
        return self.cipher.decrypt(value[:12], value[12:], binding.encode())


def is_encrypted(archive: Path) -> bool:
    with archive.open("rb") as source:
        return source.read(len(MAGIC)) == MAGIC


@contextmanager
def prepare_import(archive: Path, password: str | None, config_path: Path):
    workspace, database = session_paths(config_path)
    settings_path = config_path.with_name("alamp_config.json")

    # replace_agent uses atomic renames. XDG data and config can be on different
    # filesystems, in which case it rolls back the import and reports the error.
    with TemporaryDirectory(prefix=".agent-import-", dir=database.parent) as directory:
        stage = Path(directory)
        if password is not None:
            plaintext = stage / ".decrypted.zip"
            try:
                decrypt_zip(archive, plaintext, password)
            except InvalidTag as error:
                raise ValueError("Неверный пароль или повреждённый архив.") from error
            archive = plaintext
        unpack_archive(archive, stage)

        config = read_config(stage / "config.json")
        services = read_config(stage / "alamp_config.json")
        source_workspace = config.setdefault("agents", {}).setdefault("defaults", {}).get("workspace")
        config["agents"]["defaults"]["workspace"] = str(workspace)
        websocket = config.setdefault("channels", {}).setdefault("websocket", {})
        websocket.update(enabled=True, host="127.0.0.1")
        websocket.pop("port", None)
        gateway = config.setdefault("gateway", {})
        gateway["host"] = "127.0.0.1"
        gateway.pop("port", None)
        gateway.pop("health", None)
        retarget_android_mcp(config, config_path.parent)
        Config.model_validate(_migrate_config(config.copy()))

        local = read_config(settings_path)
        profiles = services.get("profiles")
        services["profiles"] = {**(profiles if isinstance(profiles, dict) else {}), **local["profiles"]}
        services["lan_transfer_port"] = local["lan_transfer_port"]

        incoming_db = stage / "sessions.sqlite3"
        validate_database(incoming_db, len(_SCHEMA_MIGRATIONS), loadable_path())
        agent_id = prepare_catalog(incoming_db, revoke_remote_permissions=True)
        credentials = None
        if (stage / FILENAME).is_file():
            owner = validate_store(stage / FILENAME, allow_legacy=True, encoding=2)
            if owner is not None:
                codec = CredentialCodec(config_path.with_name("credentials.key"))
                convert_store(stage / FILENAME, agent_id, codec, exporting=False)
                credentials = config_path.parent / "agents" / agent_id / FILENAME
                credentials.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        retarget_session_workspaces(incoming_db, workspace, [source_workspace])
        _write_config(stage / "config.json", config)
        _write_config(stage / "alamp_config.json", services)
        def install():
            with _agent_files:
                replace_agent(stage, workspace, database, config_path, settings_path, credentials)

        yield install


def export_agent(destination: Path, password: str | None, config: Path) -> None:
    workspace, database = session_paths(config)
    with TemporaryDirectory(prefix=".agent-export-", dir=database.parent) as directory:
        snapshot = Path(directory)
        with _agent_files:
            snapshot_agent(snapshot, workspace, database, config, config.with_name("alamp_config.json"))
            agent_id = prepare_catalog(snapshot / "sessions.sqlite3", assign_identity=False)
            if agent_id is not None:
                credentials = config.parent / "agents" / agent_id / FILENAME
                if credentials.is_file():
                    snapshot_database(credentials, snapshot / FILENAME)
                    codec = CredentialCodec(config.with_name("credentials.key"))
                    convert_store(snapshot / FILENAME, agent_id, codec, exporting=True)
        with NamedTemporaryFile(dir=destination.parent, prefix=".agent-export-", delete=False) as file:
            temporary = Path(file.name)
        try:
            if password is None:
                write_archive(snapshot, temporary)
            else:
                with encrypted_zip(temporary, password) as output:
                    write_archive(snapshot, output)
            temporary.replace(destination)
        finally:
            temporary.unlink(missing_ok=True)
