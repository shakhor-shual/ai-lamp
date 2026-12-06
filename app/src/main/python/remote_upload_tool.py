"""Publish a workspace file under a new name on SMB or SFTP."""

import asyncio
import json
import posixpath
import stat
import time
from contextlib import closing, suppress
from pathlib import Path
from uuid import uuid4

from nanobot.agent.tools.base import Tool
from remote_connections import ProfileError, ssh_connection
from remote_download_tool import _ERRORS, _MAX_BYTES, _SSH_ERRORS, _TIMEOUT_SECONDS, _resolve_profile
from smb_file_tools import _lookup as _lookup_smb, _relative_path
from ssh_exec_tool import _lookup as _lookup_ssh
from ssh_file_tools import _project_path

_UPLOAD_ERRORS = {
    **_ERRORS,
    "denied": "Enable uploads in the SMB profile or Files and commands in the SSH profile.",
    "source": "Choose a regular file inside the workspace.",
    "exists": "The destination already exists. Choose a different path.",
    "too_large": "The file exceeds the 16 MiB upload limit.",
}


def _local_source(workspace, path):
    root = Path(workspace).resolve(strict=True)
    try:
        source = (root / path).resolve(strict=True)
        if not source.is_relative_to(root):
            raise ProfileError("source")
        info = source.stat()
    except (OSError, ValueError, RuntimeError):
        raise ProfileError("source") from None
    if not stat.S_ISREG(info.st_mode):
        raise ProfileError("source")
    if info.st_size > _MAX_BYTES:
        raise ProfileError("too_large")
    return source


def _exists(sftp, path):
    try:
        sftp.lstat(path)
    except FileNotFoundError:
        return False
    return True


def _sftp_upload(settings, secrets, path, source):
    deadline = time.monotonic() + _TIMEOUT_SECONDS
    with ssh_connection(settings, secrets) as client, closing(client.open_sftp()) as sftp:
        sftp.get_channel().settimeout(6)
        parent, _, name = path.rpartition("/")
        parent = _project_path(sftp, settings.get("directory"), parent or ".")
        target = posixpath.join(parent, name)
        if _exists(sftp, target):
            raise ProfileError("exists")
        temporary = posixpath.join(parent, f".ailamp-upload-{uuid4().hex}")
        created = False
        total = 0
        try:
            with source.open("rb") as stream, sftp.open(temporary, "wx") as output:
                created = True
                while True:
                    if time.monotonic() >= deadline:
                        raise ProfileError("timeout")
                    block = stream.read(64 * 1024)
                    if not block:
                        break
                    total += len(block)
                    if total > _MAX_BYTES:
                        raise ProfileError("too_large")
                    output.write(block)
            try:
                # Standard SFTP rename rejects an existing destination.
                sftp.rename(temporary, target)
            except OSError:
                if _exists(sftp, target):
                    raise ProfileError("exists") from None
                raise
            created = False
        finally:
            if created:
                with suppress(OSError):
                    sftp.remove(temporary)
        return total


def _run(profile, source, path, group, protocol):
    path = _relative_path(path)
    if not path:
        raise ProfileError("path")
    workspace, data_dir, row, codec = _resolve_profile(profile, group, protocol)
    local_file = _local_source(workspace, source)
    group = row["group"]
    if row["kind"] == "smb":
        from com.ailamp.app import SmbAgentFiles

        current, password = _lookup_smb(data_dir, codec, profile, group, for_upload=True, expected_id=row["id"])
        result = json.loads(str(SmbAgentFiles().run(
            json.dumps(current["settings"], ensure_ascii=False), password, "upload", path, str(local_file)
        )))
        if result.get("status") != "ok":
            raise ProfileError(result.get("status", "unavailable"))
        return {"path": path, "size": result["size"], "protocol": "smb"}
    settings, secrets = _lookup_ssh(data_dir, profile, group, codec, sftp_only=True, expected_id=row["id"])
    if settings["access_mode"] != "full":
        raise ProfileError("denied")
    size = _sftp_upload(settings, secrets, path, local_file)
    return {"path": path, "size": size, "protocol": "sftp"}


class RemoteUploadTool(Tool):
    name = "remote_upload"
    description = (
        "Upload a workspace file up to 16 MiB to a new path in an SMB or SFTP profile. "
        "Use smb_browse (profiles) or ssh_list to discover profiles. SMB requires upload permission "
        "and SFTP requires Files and commands access. The destination parent directory must exist. "
        "Choose a new name when sending back an edited copy. Existing files are never replaced."
    )
    parameters = {
        "type": "object",
        "properties": {
            "profile": {"type": "string", "minLength": 1},
            "source": {"type": "string", "minLength": 1, "description": "Path of the local workspace file."},
            "path": {"type": "string", "minLength": 1, "maxLength": 1024,
                     "description": "New file path relative to the remote profile folder."},
            "group": {"type": "string"},
            "protocol": {"type": "string", "enum": ["smb", "sftp"]},
        },
        "required": ["profile", "source", "path"],
        "additionalProperties": False,
    }

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self, profile: str, source: str, path: str, group: str | None = None,
                      protocol: str | None = None) -> str:
        try:
            result = await asyncio.to_thread(_run, profile, source, path, group, protocol)
            return json.dumps(result, ensure_ascii=False)
        except ProfileError as error:
            code = str(error)
            return self.error(_UPLOAD_ERRORS.get(code) or _SSH_ERRORS.get(code) or "The remote upload failed.")
        except TimeoutError:
            return self.error(_UPLOAD_ERRORS["timeout"])
        except Exception:
            return self.error("Could not upload the file. Check the connection and permissions in AI-Lamp.")
