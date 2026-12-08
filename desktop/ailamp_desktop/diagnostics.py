"""Service and model checks for the desktop diagnostics screen."""

import asyncio
import base64
import os
import re
import shutil
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from queue import Empty, SimpleQueue

import httpx
from PySide6.QtCore import QTimer
from PySide6.QtGui import QDesktopServices
from PySide6.QtWidgets import (
    QComboBox, QDialog, QHBoxLayout, QLabel, QPushButton, QTabWidget, QTableWidget,
    QTableWidgetItem, QVBoxLayout, QWidget,
)
from nanobot.audio.transcription import (
    TranscriptionIngressError, resolve_transcription_config, transcribe_audio_data_url,
)
from nanobot.config.loader import load_config, resolve_env_refs
from nanobot.providers.registry import find_by_name

from . import bundle  # Registers the shared Android Python modules.
from .paths import mcp_servers, read_config
from model_setup import _check


HTTP_ERRORS = {
    400: "diag_test_rejected", 401: "diag_key_rejected", 402: "diag_payment",
    403: "diag_forbidden", 404: "diag_not_found", 405: "diag_method_unsupported",
    422: "diag_test_rejected", 429: "diag_rate_limit", 501: "diag_method_unsupported",
}


@dataclass
class Result:
    label: str
    detail: str
    key: str
    status: int = 0


def endpoint(address, suffix, *, models=False):
    url = httpx.URL(address)
    if url.scheme not in ("http", "https") or not url.host:
        raise ValueError("Invalid service URL")
    path = url.path.rstrip("/")
    if models:
        for ending in ("/chat/completions", "/responses", "/messages", "/models"):
            if path.endswith(ending):
                path = path.removesuffix(ending)
                break
    if not path and url.host in ("openrouter.ai", "api.openai.com", "api.groq.com"):
        path = {"openrouter.ai": "/api/v1", "api.openai.com": "/v1", "api.groq.com": "/openai/v1"}[url.host]
    if suffix == "embeddings" and path and not path.endswith("/embeddings") and not re.search(r"/v\d+$", path):
        path += "/v1"
    if suffix == "embeddings" and not path:
        path = "/v1"
    if not path.endswith("/" + suffix):
        path += "/" + suffix
    return url.copy_with(path=path)


def verdict(response, success):
    code = response.status_code
    if 200 <= code < 300:
        return success
    if 300 <= code < 400:
        return "diag_redirect"
    return HTTP_ERRORS.get(code, "diag_server_error" if code >= 500 else "diag_request_rejected")


async def http_check(client, label, address, success, *, suffix=None, token=None, header="Authorization",
               extra_headers=None, payload=None):
    try:
        address = resolve_env_refs(address)
        url = endpoint(address, suffix, models=suffix == "models") if suffix else httpx.URL(address)
        if url.scheme not in ("http", "https") or not url.host:
            raise ValueError("Invalid service URL")
        # Strip credentials and query parameters from the displayed address.
        display = str(url.copy_with(username=None, password=None, query=None, fragment=None))
        headers = {key: resolve_env_refs(value) for key, value in (extra_headers or {}).items()}
        if token:
            token = resolve_env_refs(token)
            headers[header] = f"Bearer {token}" if header == "Authorization" else token
        method = "POST" if payload is not None else "GET"
        async with client.stream(method, url, headers=headers, json=payload) as response:
            key = "diag_auth_required" if response.status_code == 401 and not headers else verdict(response, success)
            return Result(label, display, key, response.status_code)
    except httpx.TimeoutException:
        return Result(label, "", "diag_timeout")
    except httpx.ConnectError as error:
        return Result(label, "", "diag_tls" if "CERTIFICATE_VERIFY_FAILED" in str(error) else "diag_connection_error")
    except httpx.HTTPError:
        return Result(label, "", "diag_connection_error")
    except (httpx.InvalidURL, ValueError, TypeError):
        return Result(label, "", "diag_invalid_request")


async def test_services(config_path, gateway, webui, text, publish):
    async with (
        httpx.AsyncClient(timeout=5, follow_redirects=False) as remote,
        httpx.AsyncClient(timeout=2, follow_redirects=False, trust_env=False) as loopback,
        asyncio.TaskGroup() as tasks,
    ):
        slots = asyncio.Semaphore(8)

        async def run(label, check, *args, **kwargs):
            try:
                # The deadline includes waiting for a slot and all phases of the request.
                async with asyncio.timeout(10):
                    async with slots:
                        result = await check(*args, **kwargs)
            except TimeoutError:
                result = Result(label, "", "diag_timeout")
            except Exception:
                result = Result(label, "", "diag_invalid_request")
            publish(result)

        def http(label, address, success, *, client=remote, **kwargs):
            tasks.create_task(run(label, http_check, client, label, address, success, **kwargs))

        http("Gateway", f"http://127.0.0.1:{gateway.health_port}/health", "diag_endpoint_ok", client=loopback)
        http("WebUI", webui, "diag_endpoint_ok", client=loopback)

        def read(path):
            try:
                return read_config(path)
            except (OSError, ValueError):
                publish(Result(path.name, "", "diag_read_failed"))
                return {}

        raw = read(config_path)
        local = read(config_path.with_name("alamp_config.json"))
        for name, provider in (raw.get("providers") or {}).items():
            if not isinstance(provider, dict):
                continue
            address = provider.get("apiBase") or provider.get("api_base")
            token = provider.get("apiKey") or provider.get("api_key")
            spec = find_by_name(name)
            if not address and token and spec:
                address = spec.default_api_base
            if not address:
                continue
            http(text("diag_models", name), address, "diag_catalog_ok", suffix="models", token=token,
                 header="X-Api-Key" if name == "minimax_anthropic" else "Authorization")
            if name == "openrouter" and token:
                try:
                    is_openrouter = httpx.URL(resolve_env_refs(address)).host == "openrouter.ai"
                except (ValueError, httpx.InvalidURL):
                    is_openrouter = False
                if is_openrouter:
                    http(text("diag_key", name), "https://openrouter.ai/api/v1/key", "diag_key_valid", token=token)

        for name, item in mcp_servers(raw).items():
            label = f"MCP · {name}"
            if not isinstance(item, dict):
                publish(Result(label, "", "diag_invalid_request"))
                continue
            if item.get("url"):
                http(label, item["url"], "diag_endpoint_ok", extra_headers=item.get("headers"))
            elif item.get("command"):
                publish(check_local_mcp(label, item))

        search = (raw.get("tools", {}).get("web", {}).get("search") or {})
        address = search.get("baseUrl") or search.get("base_url")
        if address:
            http(text("diag_search"), address, "diag_endpoint_ok")

        for index, item in enumerate(local.get("embedding_services", []), 1):
            if isinstance(item, dict) and item.get("url"):
                payload = {"model": item.get("model") or "BAAI/bge-m3", "input": "AI-Lamp test"}
                if item.get("dimensions"):
                    payload["dimensions"] = item["dimensions"]
                http(text("diag_embeddings", index), item["url"], "diag_embedding_ok",
                     suffix="embeddings", token=item.get("api_key"), payload=payload)

        if raw:
            try:
                transcription = resolve_transcription_config(load_config(config_path))
            except (OSError, ValueError, RuntimeError):
                publish(Result(config_path.name, "", "diag_invalid_request"))
            else:
                if transcription.enabled and transcription.configured:
                    label = text("diag_stt", transcription.provider)
                    tasks.create_task(run(label, check_audio, label, transcription))


def check_local_mcp(label, item):
    try:
        cwd = resolve_env_refs(item.get("cwd") or "")
        command = resolve_env_refs(item["command"])
    except ValueError:
        return Result(label, "", "diag_invalid_request")
    if cwd and not Path(cwd).expanduser().is_dir():
        return Result(label, cwd, "diag_mcp_cwd")
    if not shutil.which(os.path.expanduser(command)):
        return Result(label, command, "diag_mcp_command")
    return Result(label, cwd, "diag_mcp_local")


async def check_audio(label, transcription):
    sample = Path(__file__).resolve().parents[2] / "app/src/main/res/raw/diagnostic_speech.wav"
    encoded = base64.b64encode(sample.read_bytes()).decode()
    try:
        await transcribe_audio_data_url("data:audio/wav;base64," + encoded, transcription)
        return Result(label, "", "diag_audio_ok")
    except TranscriptionIngressError as error:
        status = error.extra.get("status_code") or error.extra.get("status") or 0
        key = HTTP_ERRORS.get(status, "diag_test_rejected")
        return Result(label, "", key, status if isinstance(status, int) else 0)


class DiagnosticsDialog(QDialog):
    def __init__(self, window):
        super().__init__(window)
        self.window = window
        self.text = window.text
        self.setWindowTitle(self.text("service_diagnostics_title"))
        self.resize(800, 490)
        self.pool = ThreadPoolExecutor(max_workers=1)
        self.task = None
        self.results = SimpleQueue()
        self.timer = QTimer(self, interval=100)
        self.timer.timeout.connect(self.complete)
        self.notice = QLabel()
        self.notice.setWordWrap(True)
        tabs = QTabWidget()
        self.table = QTableWidget(0, 3)
        self.table.setEditTriggers(QTableWidget.EditTrigger.NoEditTriggers)
        self.table.setHorizontalHeaderLabels([self.text("diag_services_tab"), "URL / PATH", self.text("diag_result")])
        self.table.horizontalHeader().setStretchLastSection(True)
        tabs.addTab(self.table, self.text("diag_services_tab"))

        presets_page = QWidget()
        presets_layout = QVBoxLayout(presets_page)
        self.presets = QComboBox()
        presets_layout.addWidget(self.presets)
        self.preset_test = QPushButton(self.text("diag_check_preset"))
        self.preset_test.clicked.connect(self.check_preset)
        presets_layout.addWidget(self.preset_test)
        presets_layout.addStretch()
        tabs.addTab(presets_page, self.text("diag_presets_tab"))

        layout = QVBoxLayout(self)
        layout.addWidget(tabs)
        layout.addWidget(self.notice)
        actions = QHBoxLayout()
        layout.addLayout(actions)
        self.retry = QPushButton(self.text("repeat_diagnostics"))
        self.retry.clicked.connect(self.check_services)
        actions.addWidget(self.retry)
        self.control = QPushButton()
        self.control.clicked.connect(self.control_gateway)
        actions.addWidget(self.control)
        log = QPushButton(self.text("log"))
        log.clicked.connect(self.open_log)
        actions.addWidget(log)
        self.update_gateway()
        self.window.gateway_start_changed.connect(self.update_gateway)
        try:
            config = load_config(window.config)
            for name, preset in {"default": config.resolve_default_preset(), **config.model_presets}.items():
                if preset.model.strip():
                    self.presets.addItem(f"{name} · {preset.model}", name)
        except (ValueError, OSError, RuntimeError):
            self.notice.setText(self.text("diag_presets_failed"))
        self.preset_test.setEnabled(self.presets.count() > 0)
        self.notice.setText(self.text("diag_pending"))
        QTimer.singleShot(0, self, self.check_services)

    def format_text(self, key, *values):
        value = self.text(key)
        for i, replacement in enumerate(values, 1):
            value = value.replace(f"%{i}$s", str(replacement)).replace(f"%{i}$d", str(replacement))
        return value

    def start(self, action, callback, status):
        if self.task is None:
            self.notice.setText(self.text(status))
            self.retry.setEnabled(False)
            self.preset_test.setEnabled(False)
            error_key = "diag_invalid_request" if status == "diag_checking" else "diag_presets_failed"
            self.task = self.pool.submit(action), callback, error_key
            self.timer.start()

    def check_services(self):
        if self.task is not None:
            return
        self.table.setRowCount(0)
        config = self.window.config
        gateway = self.window.gateway
        webui = self.window.url.toString()
        self.start(lambda: asyncio.run(test_services(config, gateway, webui, self.format_text, self.results.put)),
                   lambda _: self.notice.setText(self.text("diag_done")), "diag_checking")

    def check_preset(self):
        name = self.presets.currentData()

        async def probe():
            config = load_config(self.window.config)
            config.agents.defaults.fallback_models = []
            async with asyncio.timeout(15):
                return await _check(config, name, max_tokens=16)

        def display(result):
            result = result or {}
            key = {
                "key": "diag_key_rejected", "timeout": "diag_timeout", "connection": "diag_connection_error",
            }.get(result.get("error"), "diag_test_rejected" if result.get("error") else "diag_preset_ok")
            code = result.get("http")
            if code:
                key = HTTP_ERRORS.get(code, key)
            self.notice.setText(self.format_text("diag_http_result", self.text(key), code)
                                if code else self.text(key))

        self.start(lambda: asyncio.run(probe()), display, "diag_preset_checking")

    def complete(self):
        task, callback, error_key = self.task
        finished = task.done()
        self.show_results()
        if not finished:
            return
        self.timer.stop()
        self.task = None
        self.retry.setEnabled(True)
        self.preset_test.setEnabled(self.presets.count() > 0)
        try:
            callback(task.result())
        except TimeoutError:
            self.notice.setText(self.text("diag_timeout"))
        except Exception:
            self.notice.setText(self.text(error_key))

    def show_results(self):
        first_row = self.table.rowCount()
        while True:
            try:
                result = self.results.get_nowait()
            except Empty:
                break
            row = self.table.rowCount()
            self.table.insertRow(row)
            detail = self.format_text(result.key, result.label)
            if result.status:
                detail = self.format_text("diag_http_result", detail, result.status)
            for column, value in enumerate((result.label, result.detail, detail)):
                self.table.setItem(row, column, QTableWidgetItem(value))
        if self.table.rowCount() != first_row:
            self.table.resizeColumnsToContents()

    def update_gateway(self):
        if self.window.gateway_start is not None:
            self.control.setText(self.text("gateway_start"))
            self.control.setEnabled(False)
            return
        running = self.window.gateway.status().running
        self.control.setText(self.text("gateway_stop" if running else "gateway_start"))
        self.control.setEnabled(not self.window.importing)

    def control_gateway(self):
        try:
            if self.window.gateway.status().running:
                self.window.stop_gateway()
                self.notice.setText(self.text("stopped"))
            else:
                self.window.start_gateway()
        except (OSError, RuntimeError):
            self.notice.setText(self.text("gateway_failed"))
        self.update_gateway()

    def open_log(self):
        path = self.window.gateway.log
        if not path.exists():
            path = self.window.data / "gateway.log"
        if path.exists():
            from PySide6.QtCore import QUrl
            QDesktopServices.openUrl(QUrl.fromLocalFile(str(path)))

    def done(self, result):
        self.window.gateway_start_changed.disconnect(self.update_gateway)
        self.timer.stop()
        self.pool.shutdown(wait=False, cancel_futures=True)
        super().done(result)
