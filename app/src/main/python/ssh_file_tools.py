"""Read and edit bounded files inside a verified SSH project's directory."""

import asyncio
import hashlib
import json
import posixpath
import stat
from contextlib import closing, suppress
from uuid import uuid4

from nanobot.agent.tools.base import Tool

from remote_connections import ProfileError, ssh_connection
from ssh_exec_tool import _ERRORS, _lookup

_MAX_FILE = 64 * 1024
_MAX_ENTRIES = 100
_PROFILE = {
    "profile": {"type": "string", "minLength": 1},
    "group": {"type": "string"},
    "path": {"type": "string", "minLength": 1, "maxLength": 1024},
}
_FILE_ERRORS = {
    "path": "Use a relative path inside the configured SSH project folder.",
    "file": "The path does not identify a regular file.",
    "size": "File exceeds the 64 KiB limit.",
    "text": "The file must be UTF-8 text.",
    "changed": "The remote file changed. Read it again before editing.",
    "occurrences": "The old text must match exactly once. Include more surrounding text if needed.",
}


def _project_path(sftp, directory, path):
    if (not path or "\0" in path or posixpath.isabs(path) or ".." in path.split("/")):
        raise ProfileError("path")
    root = sftp.normalize(directory or ".")
    chosen = sftp.normalize(posixpath.join(root, path))
    if posixpath.commonpath((root, chosen)) != root:
        raise ProfileError("path")
    return chosen


def _read(sftp, path):
    info = sftp.stat(path)
    if not stat.S_ISREG(info.st_mode):
        raise ProfileError("file")
    with sftp.open(path, "rb") as source:
        data = source.read(_MAX_FILE + 1)
    if len(data) > _MAX_FILE:
        raise ProfileError("size")
    return data, info


def _text(data):
    try:
        text = data.decode("utf-8")
    except UnicodeError:
        raise ProfileError("text") from None
    if "\0" in text:
        raise ProfileError("text")
    return text


def _revision(data):
    return hashlib.sha256(data).hexdigest()


def _edit(sftp, path, old_text, new_text, sha256):
    data, info = _read(sftp, path)
    if _revision(data) != sha256:
        raise ProfileError("changed")
    content = _text(data)
    if not old_text or content.count(old_text) != 1:
        raise ProfileError("occurrences")
    updated = content.replace(old_text, new_text, 1).encode("utf-8")
    if len(updated) > _MAX_FILE:
        raise ProfileError("size")
    if b"\0" in updated:
        raise ProfileError("text")
    # Keep the original in place if writing or the server's atomic rename fails.
    temp = posixpath.join(posixpath.dirname(path), f".ailamp-edit-{uuid4().hex}")
    created = False
    try:
        with sftp.open(temp, "wx") as output:
            created = True
            sftp.chmod(temp, 0o600)
            output.write(updated)
        sftp.chmod(temp, stat.S_IMODE(info.st_mode) & 0o777)
        current, current_info = _read(sftp, path)
        if current != data or current_info.st_mode != info.st_mode:
            raise ProfileError("changed")
        sftp.posix_rename(temp, path)
        created = False
    finally:
        if created:
            with suppress(OSError):
                sftp.remove(temp)
    return {"status": "updated", "sha256": _revision(updated)}


def _run(operation, data_dir, codec, profile, group, path, edit):
    settings, secrets = _lookup(data_dir, profile, group, codec, sftp_only=True)
    with ssh_connection(settings, secrets) as client, closing(client.open_sftp()) as sftp:
        sftp.get_channel().settimeout(6)
        target = _project_path(sftp, settings.get("directory"), path)
        if operation == "list":
            entries = []
            with closing(sftp.listdir_iter(target, read_aheads=1)) as listing:
                for entry in listing:
                    if len(entries) >= _MAX_ENTRIES:
                        return {"entries": entries, "truncated": True}
                    mode = entry.st_mode or 0
                    kind = "directory" if stat.S_ISDIR(mode) else "file" if stat.S_ISREG(mode) else "other"
                    entries.append({"name": entry.filename, "type": kind})
            return {"entries": entries, "truncated": False}
        if operation == "read" or settings["access_mode"] == "read_only":
            data, _ = _read(sftp, target)
            result = {"text": _text(data), "sha256": _revision(data)}
            if operation == "edit":
                result.update(status="read_only", notice="This profile is read-only. No edit was applied.")
            return result
        return _edit(sftp, target, *edit)


class _SshFileTool(Tool):
    @classmethod
    def create(cls, ctx):
        return cls()

    async def perform(self, operation, profile, path, group, edit=()):
        try:
            from com.ailamp.app import RemoteCredentialCodec
            from com.chaquo.python import Python

            context = Python.getPlatform().getApplication()
            result = await asyncio.to_thread(
                _run, operation, str(context.getFilesDir().getAbsolutePath()),
                RemoteCredentialCodec(), profile, group, path, edit,
            )
            return json.dumps(result, ensure_ascii=False)
        except ProfileError as error:
            code = str(error)
            return self.error(_FILE_ERRORS.get(code) or _ERRORS.get(code) or "The SSH file operation failed.")
        except Exception:
            message = "SSH or SFTP operation failed."
            if operation == "edit":
                message += " Read the file again before retrying. The server must support atomic POSIX rename."
            return self.error(message)


class SshListDirTool(_SshFileTool):
    name = "ssh_list_dir"
    description = "List a directory in a configured SSH project. Use ssh_list to discover profiles."
    parameters = {"type": "object", "properties": _PROFILE, "required": ["profile", "path"]}

    async def execute(self, profile: str, path: str, group: str | None = None) -> str:
        return await self.perform("list", profile, path, group)


class SshReadFileTool(_SshFileTool):
    name = "ssh_read_file"
    description = "Read a UTF-8 file up to 64 KiB from an SSH project. Returns text and its SHA-256 for ssh_edit_file."
    parameters = {"type": "object", "properties": _PROFILE, "required": ["profile", "path"]}

    async def execute(self, profile: str, path: str, group: str | None = None) -> str:
        return await self.perform("read", profile, path, group)


class SshEditFileTool(_SshFileTool):
    name = "ssh_edit_file"
    description = (
        "Replace exactly one match in an existing UTF-8 file. Read it with ssh_read_file first "
        "and pass its sha256. A read-only profile returns the current file without editing. "
        "Edits require an SFTP server that supports POSIX rename."
    )
    parameters = {
        "type": "object",
        "properties": {
            **_PROFILE,
            "old_text": {"type": "string", "minLength": 1, "maxLength": _MAX_FILE},
            "new_text": {"type": "string", "maxLength": _MAX_FILE},
            "sha256": {"type": "string", "pattern": "^[0-9a-f]{64}$"},
        },
        "required": ["profile", "path", "old_text", "new_text", "sha256"],
    }

    async def execute(self, profile: str, path: str, old_text: str, new_text: str,
                      sha256: str, group: str | None = None) -> str:
        return await self.perform("edit", profile, path, group, (old_text, new_text, sha256))
