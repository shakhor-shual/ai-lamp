"""Resumable command output from tmux and screen sessions on a verified SSH host."""

import asyncio
import base64
import json
import shlex
import sqlite3
import time
from contextlib import closing
from threading import Lock
from uuid import uuid4

from nanobot.agent.tools.base import Tool

from remote_connections import ProfileError, _active
from ssh_exec_tool import _ERRORS, _lookup, _run

_LOCK = Lock()
_CHUNK = 4096
_FOLDER = '".ailamp-terminal"'
_MARKER = "AILAMP_TERMINAL"


def _remote(data_dir, profile, group, codec, connection, command):
    return json.loads(_run(data_dir, profile, group, command, codec, 8, 8192,
                           probe_tools=False, connection=connection))


def _address(settings):
    return json.dumps([settings.get(key) for key in ("host", "port", "username", "fingerprint")])


def _paths(session_id):
    return "ailamp-" + session_id, f'$HOME/{_FOLDER}/{session_id}'


def _launch(backend, session_id, command):
    name, directory = _paths(session_id)
    runner = """
cd -- "$1" || exit 125
job_dir=$HOME/.ailamp-terminal/$2
sh -c "$3" </dev/null >"$job_dir/output" 2>&1
code=$?
printf '%s\n' "$code" >"$job_dir/exit.tmp" && mv -f "$job_dir/exit.tmp" "$job_dir/exit"
exit "$code"
""".strip()
    argv = ["tmux", "new-session", "-d", "-s", name] if backend == "tmux" else ["screen", "-dmS", name]
    # The outer shell resolves its cwd, then passes it as an argument to the remote job.
    launch = shlex.join(argv + ["sh", "-c", runner, "ailamp"]) + ' "$PWD" ' + shlex.join([session_id, command])
    return f'''
umask 077
command -v {backend} >/dev/null 2>&1 || exit 127
mkdir -p "$HOME/{_FOLDER}" && mkdir "{directory}" || exit 125
{launch}
'''.strip()


def _poll_command(session_id, backend, offset):
    name, directory = _paths(session_id)
    check = f"tmux has-session -t ={name}" if backend == "tmux" else f"screen -S {name} -Q windows"
    return f'''
command -v {backend} >/dev/null 2>&1 || exit 127
job_dir="{directory}"
[ -d "$job_dir" ] || exit 125
if {check} >/dev/null 2>&1; then terminal=open; else terminal=closed; fi
if [ -f "$job_dir/exit" ]; then read -r code <"$job_dir/exit"; else code=unknown; fi
if [ -f "$job_dir/output" ]; then size=$(wc -c <"$job_dir/output"); else size=0; fi
printf '{_MARKER} %s %s %s\n' "$terminal" "$code" "$size"
if [ "$size" -gt {offset} ]; then
  tail -c +{offset + 1} "$job_dir/output" | head -c {_CHUNK} | base64
fi
'''.strip()


def _read_poll(result, offset):
    if result["status"] != "completed" or result["exit_code"] != 0:
        return {"terminal": "unknown", "command": "unknown", "exit_code": None, "output": ""}, offset
    lines = result["stdout"].splitlines()
    for index, line in enumerate(lines):
        if line.startswith(_MARKER + " "):
            _, terminal, code, size = line.split()
            chunk = base64.b64decode("".join(lines[index + 1:]), validate=True)
            position = offset + len(chunk)
            return {
                "terminal": terminal,
                "command": "exited" if code != "unknown" else ("running" if terminal == "open" else "unknown"),
                "exit_code": None if code == "unknown" else int(code),
                "output": chunk.decode(errors="replace"),
                "more_output": int(size) > position,
            }, position
    return {"terminal": "unknown", "command": "unknown", "exit_code": None, "output": ""}, offset


def _manage(data_dir, codec, action, profile, group, backend, command, session_id, yield_time_ms):
    _, _, vault = _active(data_dir)
    with closing(sqlite3.connect(vault.with_name("ssh_terminal_sessions.sqlite3"))) as db, db:
        db.row_factory = sqlite3.Row
        db.execute("""CREATE TABLE IF NOT EXISTS terminal_sessions (
            id TEXT PRIMARY KEY, profile TEXT NOT NULL, group_name TEXT, backend TEXT NOT NULL,
            address TEXT NOT NULL, offset INTEGER NOT NULL DEFAULT 0, launch_state TEXT NOT NULL
        )""")
        if action == "list":
            return {"sessions": [dict(row) for row in db.execute(
                """SELECT id AS session_id, profile, group_name AS "group", backend, launch_state
                   FROM terminal_sessions WHERE (? IS NULL OR profile = ?) ORDER BY rowid DESC LIMIT 50""",
                (profile, profile),
            )]}
        if action == "start":
            connection = _lookup(data_dir, profile, group, codec)
            session_id = uuid4().hex
            db.execute("INSERT INTO terminal_sessions VALUES (?,?,?,?,?,0,'unknown')",
                       (session_id, profile, group, backend, _address(connection[0])))
            # Persist the ID before contacting the server, including when the reply is lost.
            db.commit()
            try:
                result = _remote(data_dir, profile, group, codec, connection, _launch(backend, session_id, command))
            except Exception:
                return {"session_id": session_id, "backend": backend, "launch_state": "unknown"}
            state = "unknown"
            if result["status"] == "completed":
                state = {0: "started", 127: "backend_missing", 125: "setup_failed"}.get(
                    result["exit_code"], "launch_failed"
                )
            db.execute("UPDATE terminal_sessions SET launch_state=? WHERE id=?", (state, session_id))
            return {"session_id": session_id, "backend": backend, "launch_state": state}
        row = db.execute("SELECT * FROM terminal_sessions WHERE id=?", (session_id,)).fetchone()
        if row is None:
            raise ProfileError("session")
        connection = _lookup(data_dir, row["profile"], row["group_name"], codec)
        if _address(connection[0]) != row["address"]:
            raise ProfileError("changed_profile")
        if yield_time_ms:
            time.sleep(yield_time_ms / 1000)
        result = _remote(data_dir, row["profile"], row["group_name"], codec, connection,
                         _poll_command(session_id, row["backend"], row["offset"]))
        parsed, position = _read_poll(result, row["offset"])
        db.execute("UPDATE terminal_sessions SET offset=? WHERE id=?", (position, session_id))
        return {"session_id": session_id, "backend": row["backend"], **parsed}


def _locked_manage(*args):
    with _LOCK:
        return _manage(*args)


class SshTerminalTool(Tool):
    name = "ssh_terminal"
    description = (
        "Run a long command in tmux or screen on a verified SSH host. Unlike ssh_exec, the terminal lives "
        "on the server after SSH disconnects. start requires profile, backend and command. "
        "poll takes session_id and returns fresh output and remote exit code if available. "
        "list shows sessions started by this tool, optionally filtered by profile. "
        "Use ssh_list to discover profiles. An unknown launch status is not a reason to run the command again."
    )
    parameters = {
        "type": "object",
        "properties": {
            "action": {"type": "string", "enum": ["start", "poll", "list"]},
            "profile": {"type": "string", "minLength": 1},
            "group": {"type": "string"},
            "backend": {"type": "string", "enum": ["tmux", "screen"]},
            "command": {"type": "string", "minLength": 1, "maxLength": 8192},
            "session_id": {"type": "string", "pattern": "^[0-9a-f]{32}$"},
            "yield_time_ms": {"type": "integer", "minimum": 0, "maximum": 3000,
                              "description": "Optional delay before polling, in milliseconds."},
        },
        "required": ["action"],
        "additionalProperties": False,
    }

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self, action, profile=None, group=None, backend=None, command=None,
                      session_id=None, yield_time_ms=0):
        if action not in ("start", "poll", "list"):
            return self.error("Use start, poll, or list.")
        if action == "start" and (not profile or backend not in ("tmux", "screen")
                                  or not command or not command.strip() or len(command) > 8192 or "\0" in command):
            return self.error("start requires profile, backend (tmux or screen), and command.")
        if action == "poll" and (not session_id or len(session_id) != 32
                                 or any(c not in "0123456789abcdef" for c in session_id)):
            return self.error("poll requires the session_id returned by start or list.")
        if type(yield_time_ms) is not int or not 0 <= yield_time_ms <= 3000:
            return self.error("yield_time_ms must be an integer from 0 to 3000.")
        try:
            from com.ailamp.app import RemoteCredentialCodec
            from com.chaquo.python import Python

            context = Python.getPlatform().getApplication()
            result = await asyncio.to_thread(
                _locked_manage, str(context.getFilesDir().getAbsolutePath()), RemoteCredentialCodec(),
                action, profile, group, backend, command, session_id, yield_time_ms,
            )
            return json.dumps(result, ensure_ascii=False)
        except ProfileError as error:
            message = {"session": "Session not found. Call ssh_terminal with action list.",
                       "changed_profile": "The SSH profile now points to a different host or account."}
            return self.error(message.get(str(error), _ERRORS.get(str(error), "SSH terminal is unavailable.")))
        except Exception:
            return self.error("SSH terminal could not read the result. List or poll before trying to start again.")
