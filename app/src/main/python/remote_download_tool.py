"""Download one file from a user-configured SMB or SFTP folder."""

import asyncio
import hashlib
import json
import shutil
import stat
import tempfile
import time
from contextlib import closing
from pathlib import Path

from nanobot.agent.tools.base import Tool
from remote_connections import ProfileError, _active, _connect, _list, ssh_connection
from smb_file_tools import _lookup as _lookup_smb, _relative_path
from ssh_exec_tool import _ERRORS as _SSH_ERRORS, _lookup as _lookup_ssh
from ssh_file_tools import _project_path

_MAX_BYTES = 16 * 1024 * 1024
_TIMEOUT_SECONDS = 30
_KINDS = {"smb": "smb", "sftp": "ssh"}
_ERRORS = {
    "unavailable": "The connection catalog is unavailable.",
    "profile": "No matching profile. Use smb_browse (profiles) or ssh_list.",
    "ambiguous": "Multiple profiles match. Pass protocol and, if needed, group.",
    "denied": "Ask the user to enable file access for this profile in External connections.",
    "credentials": "The profile credentials are missing or unavailable.",
    "path": "Use a relative path to a file inside the profile folder, with / separators.",
    "file": "The path does not identify a regular file.",
    "too_large": "The file exceeds the 16 MiB download limit.",
    "workspace": "The workspace temporary directory is unavailable.",
    "changed": "The remote file changed during the download. Try again.",
    "timeout": "The transfer timed out. Try again with a smaller file.",
}


def _select(profiles, name, group, protocol):
    kind = _KINDS.get(protocol)
    if protocol is not None and kind is None:
        raise ProfileError("profile")
    matches = [
        row for row in profiles if row["name"] == name and row["kind"] in _KINDS.values()
        and (kind is None or row["kind"] == kind)
        and (group is None or row["group"] == group)
    ]
    if len(matches) != 1:
        raise ProfileError("ambiguous" if matches else "profile")
    return matches[0]


def _sftp_download(settings, secrets, path, destination):
    deadline = time.monotonic() + _TIMEOUT_SECONDS
    with ssh_connection(settings, secrets) as client, closing(client.open_sftp()) as sftp:
        sftp.get_channel().settimeout(6)
        target = _project_path(sftp, settings.get("directory"), path)
        info = sftp.stat(target)
        if not stat.S_ISREG(info.st_mode or 0):
            raise ProfileError("file")
        if info.st_size is not None and info.st_size > _MAX_BYTES:
            raise ProfileError("too_large")
        with sftp.open(target, "rb") as source, destination.open("xb") as output:
            before = source.stat()
            total = 0
            while True:
                if time.monotonic() >= deadline:
                    raise ProfileError("timeout")
                block = source.read(64 * 1024)
                if not block:
                    break
                total += len(block)
                if total > _MAX_BYTES:
                    raise ProfileError("too_large")
                output.write(block)
            after = source.stat()
        if ((before.st_size, before.st_mtime) != (after.st_size, after.st_mtime)
                or (after.st_size is not None and after.st_size != total)):
            raise ProfileError("changed")
        return {"size": total, "last_write": after.st_mtime}


def _smb_download(settings, password, path, destination):
    from com.ailamp.app import SmbAgentFiles

    result = json.loads(str(SmbAgentFiles().run(
        json.dumps(settings, ensure_ascii=False), password, "download", path, str(destination)
    )))
    if result.get("status") != "ok":
        raise ProfileError(result.get("status", "unavailable"))
    return result


def _save_copy(workspace, row, protocol, path, transfer):
    workspace = Path(workspace).resolve(strict=True)
    root = workspace
    for part in ("tmp", "remote"):
        root = root / part
        try:
            root.mkdir(mode=0o700, exist_ok=True)
        except OSError:
            raise ProfileError("workspace") from None
        if root.resolve() != root or not root.is_dir():
            raise ProfileError("workspace")
    directory = Path(tempfile.mkdtemp(dir=root))
    destination = directory / path.rsplit("/", 1)[-1]
    metadata = root / f".{directory.name}.json"
    metadata_created = False
    try:
        result = transfer(path, destination)
        with destination.open("rb") as stream:
            sha256 = hashlib.file_digest(stream, "sha256").hexdigest()
        relative = destination.relative_to(workspace).as_posix()
        with metadata.open("x", encoding="utf-8") as output:
            metadata_created = True
            json.dump({
                "protocol": protocol, "profile_id": row["id"], "remote_path": path,
                "local_path": relative, "size": result["size"],
                "last_write": result["last_write"], "sha256": sha256,
            }, output, ensure_ascii=False)
        return {"path": relative, "size": result["size"], "protocol": protocol}
    except Exception:
        shutil.rmtree(directory, ignore_errors=True)
        if metadata_created:
            metadata.unlink(missing_ok=True)
        raise


def _resolve_profile(profile, group, protocol):
    from com.ailamp.app import RemoteCredentialCodec
    from com.chaquo.python import Python
    from start_gateway import _gateway_paths

    if _gateway_paths is None:
        raise ProfileError("unavailable")
    workspace = _gateway_paths[0]
    data_dir = str(Python.getPlatform().getApplication().getFilesDir().getAbsolutePath())
    database, _, _ = _active(data_dir)
    with closing(_connect(database)) as db:
        db.execute("PRAGMA query_only=ON")
        row = _select(_list(db), profile, group, protocol)
    return workspace, data_dir, row, RemoteCredentialCodec()


def _run(profile, path, group, protocol):
    path = _relative_path(path)
    if not path:
        raise ProfileError("path")
    workspace, data_dir, row, codec = _resolve_profile(profile, group, protocol)
    group = row["group"]
    if row["kind"] == "smb":
        current, password = _lookup_smb(data_dir, codec, profile, group)
        if current["id"] != row["id"]:
            raise ProfileError("profile")
        return _save_copy(workspace, current, "smb", path, lambda source, destination:
                          _smb_download(current["settings"], password, source, destination))
    settings, secrets = _lookup_ssh(data_dir, profile, group, codec, sftp_only=True, expected_id=row["id"])
    return _save_copy(workspace, row, "sftp", path, lambda source, destination:
                      _sftp_download(settings, secrets, source, destination))


class RemoteDownloadTool(Tool):
    name = "remote_download"
    description = (
        "Download one file up to 16 MiB from a user-enabled SMB or SFTP profile into workspace/tmp/remote. "
        "Use smb_browse or ssh_list and ssh_list_dir to find the profile and file. Paths are relative to "
        "the profile folder. Protocol is inferred unless ambiguous. Returns a workspace path for "
        "ordinary file tools or document_file. The remote source is not modified."
    )
    parameters = {
        "type": "object",
        "properties": {
            "profile": {"type": "string", "minLength": 1},
            "path": {"type": "string", "minLength": 1, "maxLength": 1024},
            "group": {"type": "string"},
            "protocol": {"type": "string", "enum": ["smb", "sftp"]},
        },
        "required": ["profile", "path"],
        "additionalProperties": False,
    }

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self, profile: str, path: str, group: str | None = None,
                      protocol: str | None = None) -> str:
        try:
            result = await asyncio.to_thread(_run, profile, path, group, protocol)
            return json.dumps(result, ensure_ascii=False)
        except ProfileError as error:
            code = str(error)
            return self.error(_ERRORS.get(code) or _SSH_ERRORS.get(code) or "The remote download failed.")
        except TimeoutError:
            return self.error(_ERRORS["timeout"])
        except Exception:
            return self.error("Could not download the file. Check the connection and permissions in AI-Lamp.")
