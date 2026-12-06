"""Browse approved SMB folders."""

import asyncio
import json
from contextlib import closing

from nanobot.agent.tools.base import Tool
from remote_connections import (
    ProfileError, _active, _connect, _list, _secret_map, read_profile_secrets, validate_store,
)

_ERRORS = {
    "unavailable": "The connection catalog is unavailable.",
    "profile": "No matching SMB profile. Use smb_browse with action profiles.",
    "ambiguous": "Multiple SMB profiles match. Pass the group as well as the profile name.",
    "denied": "Ask the user to allow browsing and downloading in this SMB profile.",
    "credentials": "The saved SMB password is unavailable.",
    "path": "Use a relative path inside the configured SMB folder.",
    "query": "Supply a name or glob pattern for find.",
}
_PROFILE = {
    "profile": {"type": "string", "minLength": 1},
    "group": {"type": "string"},
    "path": {"type": "string", "maxLength": 1024},
}


def _lookup(data_dir, codec, profile, group, *, for_upload=False, expected_id=None):
    database, owner, vault = _active(data_dir)
    with closing(_connect(database)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("BEGIN")
        profiles = [row for row in _list(db) if row["kind"] == "smb"]
        if profile is None:
            return {"profiles": [
                {"profile": row["name"], "group": row["group"],
                 "read_allowed": row["smb_read"], "upload_allowed": row["smb_write"]}
                for row in profiles if row["smb_read"] or row["smb_write"]
            ]}
        matches = [
            row for row in profiles if row["name"] == profile
            and (group is None or row["group"] == group)
        ]
        if len(matches) != 1:
            raise ProfileError("ambiguous" if matches else "profile")
        row = matches[0]
        if expected_id is not None and row["id"] != expected_id:
            raise ProfileError("profile")
        if not row["smb_write" if for_upload else "smb_read"]:
            raise ProfileError("denied")
        settings = row["settings"]
        password = ""
        if settings["auth"] == "password":
            if validate_store(vault) != owner:
                raise ProfileError("credentials")
            db.execute("ATTACH DATABASE ? AS vault", (vault.as_uri() + "?mode=ro",))
            secrets = {"password": ""}
            read_profile_secrets(db, owner, codec, _secret_map(db, row["id"]), secrets)
            password = secrets["password"]
            if not password:
                raise ProfileError("credentials")
        return row, password


def _relative_path(path):
    if path in ("", "."):
        return ""
    if len(path) > 1024 or any(
        not part or len(part) > 255 or part.endswith((".", " ")) or
        any(char in '/\\:"<>|*?' or ord(char) < 32 or ord(char) == 127 for char in part)
        for part in path.split("/")
    ):
        raise ProfileError("path")
    return path


def _run(operation, profile, group, path, query):
    from com.ailamp.app import RemoteCredentialCodec, SmbAgentFiles
    from com.chaquo.python import Python
    from start_gateway import _gateway_paths

    if _gateway_paths is None:
        raise ProfileError("unavailable")
    data_dir = str(Python.getPlatform().getApplication().getFilesDir().getAbsolutePath())
    codec = RemoteCredentialCodec()
    if operation == "profiles":
        return _lookup(data_dir, codec, None, None)
    if not profile:
        raise ProfileError("profile")
    path = _relative_path(path)
    if operation == "find" and (not query.strip() or len(query) > 128):
        raise ProfileError("query")
    row, password = _lookup(data_dir, codec, profile, group)
    bridge = SmbAgentFiles()
    settings_json = json.dumps(row["settings"], ensure_ascii=False)
    return json.loads(str(bridge.run(settings_json, password, operation, path, query)))


class _SmbTool(Tool):
    @classmethod
    def create(cls, ctx):
        return cls()

    async def perform(self, operation, profile, group, path, query=""):
        try:
            result = await asyncio.to_thread(_run, operation, profile, group, path, query)
            return json.dumps(result, ensure_ascii=False)
        except ProfileError as error:
            return self.error(_ERRORS.get(str(error), "The SMB operation failed."))
        except Exception:
            return self.error("Could not access the SMB path. Check the connection and permissions in AI-Lamp.")


class SmbBrowseTool(_SmbTool):
    name = "smb_browse"
    description = (
        "List enabled SMB profiles, browse a folder, or search for file and folder names through SMB. "
        "Paths are relative to the profile folder. Find accepts case-insensitive * and ? wildcards. "
        "If truncated is true, narrow the starting folder. This tool does not read file contents."
    )
    parameters = {
        "type": "object",
        "properties": {
            **_PROFILE,
            "action": {"type": "string", "enum": ["profiles", "list_dir", "find"]},
            "query": {"type": "string", "maxLength": 128},
        },
        "required": ["action"],
        "additionalProperties": False,
    }

    async def execute(self, action: str, profile: str | None = None, group: str | None = None,
                      path: str = "", query: str = "") -> str:
        return await self.perform(action, profile, group, path, query)
