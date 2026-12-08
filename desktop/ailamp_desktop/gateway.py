"""Lifecycle for the NanoBot instance owned by this AI-Lamp configuration."""

import json
import os
import sys
import socket
import subprocess
from pathlib import Path

from filelock import FileLock
from nanobot.gateway import GatewayInstance, GatewayRuntime


class Gateway:
    def __init__(self, config: Path, web_port: int, health_port: int):
        self.instance = GatewayInstance.resolve(config_path=config)
        self.lock = FileLock(str(config.with_name("desktop-gateway.lock")), timeout=2)
        self.web_port = web_port
        self.health_port = health_port
        executable = Path(sys.executable)
        if os.name == "nt" and executable.name.lower() == "pythonw.exe":
            executable = executable.with_name("python.exe")
        self.runtime = GatewayRuntime(paths=self.instance.paths, python_executable=str(executable), popen=self.spawn)

    def spawn(self, command, *, env, **kwargs):
        env.update({
            "ALAMP_MANAGED_UPDATES": "1",
            "ALAMP_CONFIG_PATH": str(self.instance.config_path.with_name("alamp_config.json")),
            "ALAMP_WEBUI_PORT": str(self.web_port),
            "ALAMP_HEALTH_PORT": str(self.health_port),
            "NANOBOT_CHANNELS": json.dumps({"websocket": {"host": "127.0.0.1", "port": self.web_port}}),
            "NANOBOT_GATEWAY__HOST": "127.0.0.1",
            "NANOBOT_GATEWAY__PORT": str(self.health_port),
        })
        return subprocess.Popen(command, env=env, **kwargs)

    @property
    def log(self) -> Path:
        return self.instance.paths.log_path

    def status(self):
        return self.runtime.status()

    def start(self) -> None:
        with self.lock:
            self._start()

    def _start(self) -> None:
        status = self.status()
        if status.running:
            if status.port != self.health_port:
                raise RuntimeError(f"Gateway PID {status.pid}: {status.port} ≠ {self.health_port}")
            return

        # A recently closed listener can leave TIME_WAIT sockets. Only a
        # successful connection means there is a listener to account for.
        for port in (self.web_port, self.health_port):
            with socket.socket() as connection:
                connection.settimeout(0.25)
                if connection.connect_ex(("127.0.0.1", port)) == 0:
                    current = self.status()
                    if current.running and current.port == self.health_port:
                        return
                    raise RuntimeError(f"TCP 127.0.0.1:{port} is already in use.")
        result = self.runtime.start_background(self.instance.start_options(port=self.health_port))
        if not result.ok and (not result.status.running or result.status.port != self.health_port):
            raise RuntimeError(f"{result.message}\n{self.log}")

    def stop(self) -> None:
        if not self.instance.config_path.parent.is_dir():
            return
        with self.lock:
            result = self.runtime.stop(timeout_s=12)
            if not result.ok and (result.status.running or result.message != "gateway_not_running"):
                raise RuntimeError(f"{result.message}\n{self.log}")
