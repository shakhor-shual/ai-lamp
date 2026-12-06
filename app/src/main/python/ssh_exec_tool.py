"""One-shot execution on an explicitly enabled SSH profile."""

import asyncio
import json
import shlex
import sqlite3
import time
from contextlib import closing
from threading import Event, Timer

from nanobot.agent.tools.base import Tool

from remote_connections import (
    HostKeyRequired, ProfileError, _active, _connect, _list, _secret_map,
    read_profile_secrets, ssh_connection, validate_store,
)

_TIMEOUT = 30
_MAX_TIMEOUT = 120
_OUTPUT_LIMIT = 8192
_MAX_OUTPUT = 16384
_ERRORS = {
    "unavailable": "The connection catalog is unavailable.",
    "profile": "No matching SSH profile. Call ssh_list to see saved profiles.",
    "ambiguous": "Multiple SSH profiles match. Pass the group as well as the profile name.",
    "denied": "The user must allow SSH access for this profile in External connections.",
    "read_only": "This SSH profile only allows SFTP browsing; remote commands and terminals are disabled.",
    "host_mismatch": "The server key changed. Ask the user to verify it in External connections.",
    "unpinned": "The SSH server has not been verified. Ask the user to test and save this profile.",
    "credentials": "SSH credentials are missing or unavailable. Ask the user to review this profile.",
    "vpn": "The configured VPN must be connected before running commands from this profile.",
}


def _lookup(data_dir, profile, group, codec, *, sftp_only=False, expected_id=None):
    database, owner, vault = _active(data_dir)
    with closing(_connect(database)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("BEGIN")
        matches = [
            row for row in _list(db)
            if row["kind"] == "ssh" and row["name"] == profile
            and (group is None or row["group"] == group)
        ]
        if len(matches) != 1:
            raise ProfileError("ambiguous" if matches else "profile")
        row = matches[0]
        if expected_id is not None and row["id"] != expected_id:
            raise ProfileError("profile")
        mode = row["access_mode"]
        if mode == "read_only" and not sftp_only:
            raise ProfileError("read_only")
        if mode == "none":
            raise ProfileError("denied")
        settings = {**row["settings"], "access_mode": mode}
        if not settings.get("fingerprint"):
            raise ProfileError("unpinned")
        if db.execute("SELECT vpn_profile_id FROM remote_profiles WHERE id=?", (row["id"],)).fetchone()[0]:
            raise ProfileError("vpn")
        if validate_store(vault) != owner:
            raise ProfileError("credentials")
        db.execute("ATTACH DATABASE ? AS vault", (vault.as_uri() + "?mode=ro",))
        auth = settings["auth"]
        required = {"none": None, "password": "password", "key": "private_key"}[auth]
        secrets = {slot: "" for slot in ("password", "private_key", "key_passphrase")}
        read_profile_secrets(db, owner, codec, _secret_map(db, row["id"]), secrets)
        if required and not secrets.get(required):
            raise ProfileError("credentials")
        return settings, {slot: value for slot, value in secrets.items() if value}


def _run(data_dir, profile, group, command, codec, timeout_seconds=_TIMEOUT, max_output_bytes=_OUTPUT_LIMIT, *, probe_tools=True, connection=None):
    import paramiko

    settings, secrets = connection or _lookup(data_dir, profile, group, codec)
    directory = settings.get("directory")
    prefix = f"cd -- {shlex.quote(directory)} || exit $?\n" if directory else ""
    with ssh_connection(settings, secrets) as client:
        transport = client.get_transport()
        with closing(transport.open_session(timeout=5)) as channel:
            result = _read_command(
                channel, transport, prefix + command, timeout_seconds, max_output_bytes, paramiko.SSHException,
            )
        capabilities = {"tmux": None, "screen": None}
        if probe_tools:
            if result["status"] == "completed":
                capabilities = _terminal_capabilities(transport, prefix, paramiko.SSHException)
            result["remote_tools"] = capabilities
        return json.dumps(result, ensure_ascii=False)


def _terminal_capabilities(transport, prefix, ssh_error):
    tools = {"tmux": None, "screen": None}
    probe = (
        'for tool in tmux screen; do '
        'if command -v "$tool" >/dev/null 2>&1; then printf "%s=1\\n" "$tool"; '
        'else printf "%s=0\\n" "$tool"; fi; done'
    )
    try:
        with closing(transport.open_session(timeout=1)) as channel:
            result = _read_command(channel, transport, prefix + probe, 1, 512, ssh_error)
    except (OSError, EOFError, ssh_error):
        return tools
    if result["exit_code"] == 0:
        for line in result["stdout"].splitlines():
            name, _, value = line.partition("=")
            if name in tools and value in ("0", "1"):
                tools[name] = value == "1"
    return tools


def _read_command(channel, transport, command, timeout_seconds, max_output_bytes, ssh_error):
    deadline = time.monotonic() + timeout_seconds
    expired = Event()
    stdout, stderr = bytearray(), bytearray()
    truncated = False

    def close_on_timeout():
        expired.set()
        transport.close()

    def result(status, code=None):
        value = {
            "status": status, "exit_code": code,
            "stdout": stdout.decode(errors="replace"), "stderr": stderr.decode(errors="replace"),
            "truncated": truncated,
        }
        if status != "completed":
            value["notice"] = "The remote process may still be running. Check the host before retrying."
        return value

    timer = Timer(timeout_seconds, close_on_timeout)
    timer.daemon = True
    timer.start()
    try:
        # The watchdog also interrupts exec_command if the server never acknowledges it.
        channel.settimeout(timeout_seconds)
        channel.exec_command(command)
        channel.shutdown_write()
        while not expired.is_set() and time.monotonic() < deadline:
            received = False
            for ready, receive, target in (
                (channel.recv_ready, channel.recv, stdout),
                (channel.recv_stderr_ready, channel.recv_stderr, stderr),
            ):
                if ready():
                    data = receive(4096)
                    available = max_output_bytes - len(target)
                    target.extend(data[:available])
                    truncated |= len(data) > available
                    received = True
            if (channel.closed or channel.eof_received) and not channel.recv_ready() and not channel.recv_stderr_ready():
                if channel.exit_status_ready():
                    code = channel.recv_exit_status()
                    if code >= 0:
                        return result("completed", code)
                    return result("timeout" if expired.is_set() else "disconnected")
            if not received:
                expired.wait(min(0.02, max(0, deadline - time.monotonic())))
        return result("timeout")
    except (OSError, EOFError, ssh_error):
        return result("timeout" if expired.is_set() or time.monotonic() >= deadline else "disconnected")
    finally:
        timer.cancel()


def _list_ssh_profiles(database):
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
        return [
            {
                "profile": row["name"],
                "group": row["group"],
                "directory": row["settings"].get("directory") or None,
                "access_mode": row["access_mode"],
                "exec_allowed": row["access_mode"] == "full",
                "host_verified": bool(row["settings"].get("fingerprint")),
            }
            for row in _list(db) if row["kind"] == "ssh"
        ]


class SshListTool(Tool):
    name = "ssh_list"
    description = (
        "List saved SSH profiles for this agent and explain how to use ssh_exec. "
        "Call this first if you do not know which profile to use. It does not connect to any host."
    )
    parameters = {"type": "object", "properties": {}, "additionalProperties": False}

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self) -> str:
        from start_gateway import _gateway_paths

        if _gateway_paths is None:
            return self.error(_ERRORS["unavailable"])
        try:
            profiles = await asyncio.to_thread(_list_ssh_profiles, _gateway_paths[1])
        except (sqlite3.Error, OSError, ValueError):
            return self.error(_ERRORS["unavailable"])
        return json.dumps({
            "profiles": profiles,
            "help": (
                "Use ssh_exec for commands, ssh_list_dir and ssh_read_file to inspect files, "
                "and ssh_edit_file to apply one exact replacement. Pass the profile and group if needed. "
                "The command runs on the SSH server in the profile directory "
                "(or the remote login directory if none was specified). "
                "The user tests and enables profiles under Agent settings → External connections. "
                "AI-Lamp handles saved credentials internally; do not ask for secrets in chat. "
                "Optional timeout_seconds: 1–120 (default 30). Optional max_output_bytes: "
                "512–16384 per stream (default 8192)."
            ),
            "example": {"profile": "home", "group": "Office", "command": "pwd"},
        }, ensure_ascii=False)


class SshExecTool(Tool):
    name = "ssh_exec"
    description = (
        "Run one command on a user-configured SSH host, in its configured remote folder. "
        "Call ssh_list for saved profile names, groups and access status. "
        "For long-running tasks, use ssh_terminal with backend tmux or screen so you can poll the output later. "
        "Only profiles explicitly enabled for command execution can be used. "
        "Returns stdout, stderr, exit code, completion status, and remote tmux/screen availability. "
        "Timeout is measured after SSH connection and channel setup. "
        "A timeout or disconnect can leave the remote process running."
    )
    parameters = {
        "type": "object",
        "properties": {
            "profile": {"type": "string", "minLength": 1},
            "group": {"type": "string"},
            "command": {"type": "string", "minLength": 1, "maxLength": 8192},
            "timeout_seconds": {
                "type": "integer", "minimum": 1, "maximum": _MAX_TIMEOUT, "default": _TIMEOUT,
                "description": "Time allowed for the remote command after SSH channel setup, in seconds.",
            },
            "max_output_bytes": {
                "type": "integer", "minimum": 512, "maximum": _MAX_OUTPUT, "default": _OUTPUT_LIMIT,
                "description": "Maximum bytes returned separately for stdout and stderr. Extra output is discarded.",
            },
        },
        "required": ["profile", "command"],
    }

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self, profile: str, command: str, group: str | None = None,
                      timeout_seconds: int = _TIMEOUT, max_output_bytes: int = _OUTPUT_LIMIT) -> str:
        if not command.strip() or len(command) > 8192 or "\0" in command:
            return self.error("Enter a non-empty remote command of at most 8192 characters.")
        if type(timeout_seconds) is not int or not 1 <= timeout_seconds <= _MAX_TIMEOUT:
            return self.error("timeout_seconds must be an integer from 1 to 120.")
        if type(max_output_bytes) is not int or not 512 <= max_output_bytes <= _MAX_OUTPUT:
            return self.error("max_output_bytes must be an integer from 512 to 16384.")
        try:
            from com.ailamp.app import RemoteCredentialCodec
            from com.chaquo.python import Python

            context = Python.getPlatform().getApplication()
            return await asyncio.to_thread(
                _run, str(context.getFilesDir().getAbsolutePath()), profile, group,
                command, RemoteCredentialCodec(), timeout_seconds, max_output_bytes,
            )
        except HostKeyRequired:
            return self.error(_ERRORS["unpinned"])
        except ProfileError as error:
            return self.error(_ERRORS.get(str(error), "The command may have run. Check the host before retrying."))
        except (sqlite3.Error, OSError, ImportError, ValueError):
            return self.error("SSH failed. If the command had started, check the host before retrying.")
        except Exception:
            return self.error("SSH failed. Check the profile and verify the host before retrying.")
