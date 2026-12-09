"""Read from explicitly allowed HTTP profiles using credentials held by AI-Lamp."""

import asyncio
import json
from contextlib import closing

import httpx
from nanobot.agent.tools.base import Tool

from remote_connections import (
    ProfileError, _active, _connect, _http_headers, _list, _secret_map, _settings,
    read_profile_secrets,
)
from remote_credentials import validate_store

_BODY_LIMIT = 16384


def _run(data_dir, codec, action, profile, path):
    database, owner, vault = _active(data_dir)
    with closing(_connect(database)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("BEGIN")
        profiles = [row for row in _list(db) if row["kind"] == "http" and row["http_request"]]
        if action == "list":
            return {"profiles": [{"name": row["name"], "description": row["description"]} for row in profiles]}
        row = next((row for row in profiles if row["name"] == profile), None)
        if row is None:
            raise ProfileError("denied")
        settings = _settings("http", {"settings": row["settings"]})
        if not path.startswith("/") or path.startswith("//") or "\\" in path or "#" in path:
            raise ProfileError("invalid_path")
        secrets = {"api_token": ""}
        if settings["auth"] != "none":
            if validate_store(vault) != owner:
                raise ProfileError("credentials_required")
            db.execute("ATTACH DATABASE ? AS vault", (vault.as_uri() + "?mode=ro",))
            read_profile_secrets(db, owner, codec, _secret_map(db, row["id"]), secrets)
            if not secrets["api_token"]:
                raise ProfileError("credentials_required")

    with httpx.Client(timeout=8, follow_redirects=False, trust_env=False) as client:
        with client.stream("GET", settings["url"].rstrip("/") + path,
                           headers=_http_headers(settings, secrets)) as response:
            body = bytearray()
            for chunk in response.iter_bytes(chunk_size=4096):
                body.extend(chunk)
                if len(body) > _BODY_LIMIT:
                    break
            text = bytes(body).decode("utf-8", errors="replace")
            token = secrets["api_token"]
            if token:
                text = text.replace(token, "[redacted]")
            return {"status": response.status_code, "body": text[:_BODY_LIMIT],
                    "truncated": len(body) > _BODY_LIMIT}


class HttpServiceTool(Tool):
    name = "http_service"
    description = (
        "List allowed AI-Lamp HTTP profiles or send a GET request through one. "
        "Use a relative path starting with /. Saved credentials are applied internally. Redirects are not followed."
    )
    parameters = {
        "type": "object",
        "properties": {
            "action": {"type": "string", "enum": ["list", "get"]},
            "profile": {"type": "string"},
            "path": {"type": "string", "maxLength": 2048},
        },
        "required": ["action"],
    }

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self, action: str, profile: str = "", path: str = "/") -> str:
        if action not in ("list", "get") or len(path) > 2048:
            return self.error("Choose list or get and provide a valid relative path.")
        try:
            from com.ailamp.app import RemoteCredentialCodec
            from com.chaquo.python import Python

            context = Python.getPlatform().getApplication()
            result = await asyncio.to_thread(_run, str(context.getFilesDir().getAbsolutePath()),
                                             RemoteCredentialCodec(), action, profile, path)
            return json.dumps(result, ensure_ascii=False)
        except ProfileError as error:
            return self.error({
                "denied": "Choose an HTTP profile enabled in AI-Lamp agent permissions.",
                "invalid_path": "Provide a relative path such as /api/items.",
                "credentials_required": "The HTTP profile lacks credentials on this device.",
            }.get(str(error), "The HTTP profile is unavailable."))
        except Exception:
            return self.error("The HTTP request failed.")
