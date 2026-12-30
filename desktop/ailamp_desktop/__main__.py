import os
import shutil
import sys
from datetime import datetime
from http.client import HTTPConnection, HTTPException
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from filelock import FileLock, Timeout
from PySide6.QtCore import QSize, QTimer, Qt, QUrl, Signal
from PySide6.QtGui import QDesktopServices, QIcon
from PySide6.QtWidgets import (
    QApplication,
    QComboBox,
    QDockWidget,
    QFileDialog,
    QHBoxLayout,
    QInputDialog,
    QLabel,
    QLineEdit,
    QMainWindow,
    QMessageBox,
    QPushButton,
    QStackedWidget,
    QStyle,
    QToolBar,
    QToolButton,
    QVBoxLayout,
    QVBoxLayout,
    QWidget,
)

from shiboken6 import delete

from .browser import WebView2Widget, initialize_webview2, webview2_available
from .bundle import export_agent, is_encrypted, prepare_import
from .diagnostics import DiagnosticsPage
from .gateway import Gateway
from .lan_dialog import TransferPage
from .localization import LANGUAGES, Localization
from .onboarding import SetupScreen
from model_setup import _validate
from .paths import _write_config, app_paths, prepare_config, read_config, seed_sessions


WINDOW_LOCK = "desktop-instance.lock"
SHELL_HEADER_COLOR = "#37536F"  # Android's shell_header color.


def softether_server_present() -> bool:
    if shutil.which("vpnserver"):
        return True
    if sys.platform != "linux":
        return False
    if Path("/usr/local/softether/vpnserver").is_file():
        return True
    return any(
        (Path(directory) / unit).is_file()
        for directory in ("/etc/systemd/system", "/usr/local/lib/systemd/system", "/usr/lib/systemd/system")
        for unit in ("softether-vpnserver.service", "vpnserver.service")
    )


class Window(QMainWindow):
    gateway_start_changed = Signal()

    def __init__(self, config: Path, data: Path, web_port: int, health_port: int) -> None:
        super().__init__()
        self.startup_log = config.with_name("desktop-startup.log")
        self.preferences = config.with_name("desktop.json")
        self.locale = Localization(QApplication.instance())
        self.prefs = read_config(self.preferences) if self.preferences.exists() else {}
        language = self.prefs.get("language", "")
        language = language if language in LANGUAGES else ""
        self.locale.select(language)
        self.text = self.locale.text
        self.uses_webview2 = sys.platform == "win32"
        self.labels = []
        self.data = data
        self.health_port = health_port
        self.status_key = "loading"
        self.setWindowTitle("AI-Lamp")
        self.resize(1200, 800)
        self.url = QUrl(f"http://127.0.0.1:{web_port}/")
        self.status = QLabel(self.text(self.status_key), alignment=Qt.AlignmentFlag.AlignCenter)
        self.screens = QStackedWidget(self)
        self.screens.addWidget(self.status)
        self.setCentralWidget(self.screens)
        self.chat_screen = self.status
        self.navigation_pending = False
        self.service_page = None
        self.drawer_was_open = False

        self.config = config
        self.icon_path = Path(__file__).with_name("assets") / "ai-lamp.png"
        self.setup_screen = None
        needs_setup = not self.prefs.get("desktop_intro_completed") and not (
            _validate(read_config(config)).resolve_preset().model.strip()
        )
        self.web_profile = None
        if self.uses_webview2:
            self.web = WebView2Widget(self)
        else:
            from PySide6.QtWebEngineCore import QWebEngineProfile
            from PySide6.QtWebEngineWidgets import QWebEngineView

            self.web_profile = QWebEngineProfile("ai-lamp", self)
            self.web_profile.setPersistentStoragePath(str(data / "web-profile"))
            self.web_profile.setCachePath(str(data / "web-cache"))
            self.web_profile.setPersistentPermissionsPolicy(
                QWebEngineProfile.PersistentPermissionsPolicy.StoreInMemory
            )
            self.web = QWebEngineView(self.web_profile, self)
            self.web.page().permissionRequested.connect(self.request_web_permission)
        self.screens.addWidget(self.web)
        self.web.loadFinished.connect(self.page_loaded)
        self.gateway = Gateway(config, web_port, health_port)
        self.gateway_worker = ThreadPoolExecutor(max_workers=1)
        self.gateway_start = None
        self.gateway_start_timer = QTimer(self, interval=100)
        self.gateway_start_timer.timeout.connect(self.finish_gateway_start)

        self.poll = QTimer(self, interval=300)
        self.poll.timeout.connect(self.check_ready)
        startup_ms = 120000 if sys.platform == "win32" else 30000
        self.deadline = QTimer(self, interval=startup_ms, singleShot=True)
        self.deadline.timeout.connect(self.startup_timed_out)
        self.probe = None
        self.importing = False

        self.transfer = TransferPage(self)
        self.add_menu(language)
        if needs_setup or self.prefs.get("desktop_profile_pending"):
            self.show_setup(first_run=True)
        else:
            self.start_gateway()

    def request_web_permission(self, permission) -> None:
        from PySide6.QtWebEngineCore import QWebEnginePermission

        origin = permission.origin()
        if (
            permission.permissionType() != QWebEnginePermission.PermissionType.MediaAudioCapture
            or origin.scheme() != self.url.scheme()
            or origin.host() != self.url.host()
            or origin.port() != self.url.port()
        ):
            permission.deny()
            return

        answer = QMessageBox.question(
            self, "AI-Lamp", self.text("voice_mic_permission"),
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        )
        if permission.isValid():
            if answer == QMessageBox.StandardButton.Yes:
                permission.grant()
            else:
                permission.deny()

    def restart_gateway(self) -> None:
        self.gateway.stop()
        self.gateway.start()

    def start_gateway(self, *, restart=False) -> None:
        if self.gateway_start is not None:
            return
        self.stop_probe()
        self.status_key = "loading"
        if self.screens.currentWidget() is self.status:
            self.status.setText(self.text(self.status_key))
            self.status.setToolTip("")
        self.log_startup("Starting Gateway")
        self.deadline.start()
        self.gateway_start = self.gateway_worker.submit(self.restart_gateway if restart else self.gateway.start)
        self.gateway_start_timer.start()
        self.gateway_start_changed.emit()

    def finish_gateway_start(self) -> None:
        if not self.gateway_start.done():
            return
        self.gateway_start_timer.stop()
        task, self.gateway_start = self.gateway_start, None
        try:
            task.result()
        except Exception as error:
            self.deadline.stop()
            self.log_startup(f"Gateway error: {type(error).__name__}")
            self.show_gateway_failure()
            if self.screens.currentWidget() is self.status:
                self.status.setToolTip(str(error))
            self.statusBar().showMessage(str(error))
            self.gateway_start_changed.emit()
            return
        self.log_startup("Gateway start returned")
        self.poll.start()
        self.gateway_start_changed.emit()

    def add_menu(self, language: str) -> None:
        panel = QDockWidget("AI-Lamp", self)
        panel.setFeatures(QDockWidget.DockWidgetFeature.NoDockWidgetFeatures)
        header = QWidget(panel)
        header.setObjectName("aiLampMenuHeader")
        header.setStyleSheet(f"""
            QWidget#aiLampMenuHeader {{ background: {SHELL_HEADER_COLOR}; }}
            QLabel {{ color: white; }}
            QLabel#softEtherIndicator {{
                border: 1px solid #879AAC;
                border-radius: 8px;
                padding: 5px 10px;
            }}
        """)
        header_layout = QHBoxLayout(header)
        header_layout.setContentsMargins(16, 12, 16, 12)
        title = QLabel(self.text("app_name"), header)
        font = title.font()
        font.setPointSize(20)
        font.setBold(True)
        title.setFont(font)
        header_layout.addWidget(title, 1)
        self.vpn_indicator = QLabel("●  " + self.text("remote_vpn_short"), header)
        self.vpn_indicator.setObjectName("softEtherIndicator")
        self.vpn_indicator.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        header_layout.addWidget(self.vpn_indicator)
        panel.setTitleBarWidget(header)
        self.update_vpn_indicator()
        pages = QStackedWidget(panel)
        root, agent, settings = (QWidget(pages) for _ in range(3))

        def add(layout, key, action=None):
            button = QPushButton(self.text(key))
            self.labels.append((button, key))
            layout.addWidget(button)
            if action is None:
                button.setEnabled(False)
            else:
                button.clicked.connect(action)
            return button

        actions = QVBoxLayout(root)
        for key, action in (
            ("voice_chat_title", None),
            ("agent_management_title", lambda: pages.setCurrentWidget(agent)),
            ("agent_permissions", None),
            ("shell_settings_title", lambda: pages.setCurrentWidget(settings)),
            ("service_diagnostics_title", self.show_diagnostics),
            ("about_title", self.show_about),
        ):
            add(actions, key, action)
        actions.addStretch()

        def subpage(page):
            layout = QVBoxLayout(page)
            back = QPushButton("‹ AI-Lamp")
            back.clicked.connect(lambda: pages.setCurrentWidget(root))
            layout.addWidget(back)
            pages.addWidget(page)
            return layout

        pages.addWidget(root)
        agent_actions = subpage(agent)
        add(agent_actions, "model_setup_title", self.show_setup)
        add(agent_actions, "agent_export", self.export_agent)
        add(agent_actions, "agent_import", self.import_agent)
        add(agent_actions, "lan_title", self.show_transfer)
        agent_actions.addStretch()

        settings_actions = subpage(settings)
        label = QLabel(self.text("app_language"))
        self.labels.append((label, "app_language"))
        settings_actions.addWidget(label)
        self.language_picker = QComboBox(settings)
        self.language_picker.addItem(self.text("app_language_system"), "")
        for code, name in LANGUAGES.items():
            self.language_picker.addItem(name, code)
        self.language_picker.setCurrentIndex(self.language_picker.findData(language))
        self.language_picker.currentIndexChanged.connect(self.change_language)
        label.setBuddy(self.language_picker)
        settings_actions.addWidget(self.language_picker)
        add(settings_actions, "data", lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(str(self.data))))
        refresh = add(settings_actions, "reload", self.web.reload)
        self.web.loadFinished.connect(refresh.setEnabled)
        refresh.setEnabled(False)
        settings_actions.addStretch()

        panel.setWidget(pages)
        self.menu_panel = panel
        self.addDockWidget(Qt.DockWidgetArea.RightDockWidgetArea, panel)
        panel.hide()

        icon = QIcon(str(self.icon_path))
        bar = QToolBar("AI-Lamp", self)
        bar.setMovable(False)
        bar.setFloatable(False)
        toggle = QToolButton(bar)
        toggle.setObjectName("aiLampMenuButton")
        toggle.setCheckable(True)
        toggle.clicked.connect(lambda: panel.setVisible(toggle.isChecked()))
        panel.visibilityChanged.connect(toggle.setChecked)
        panel.visibilityChanged.connect(lambda visible: self.update_vpn_indicator() if visible else None)
        toggle.setIcon(icon)
        toggle.setIconSize(QSize(32, 32))
        toggle.setToolButtonStyle(Qt.ToolButtonStyle.ToolButtonIconOnly)
        self.toggle = toggle
        self.update_menu_tooltip()
        bar.addWidget(toggle)
        self.setWindowIcon(icon)
        self.addToolBar(Qt.ToolBarArea.RightToolBarArea, bar)

    def update_menu_tooltip(self) -> None:
        self.toggle.setAccessibleName(self.text("menu"))
        self.toggle.setToolTip(self.text("menu"))

    def update_vpn_indicator(self) -> None:
        description = self.text("softether_present")
        self.vpn_indicator.setAccessibleName(description)
        self.vpn_indicator.setToolTip(description)
        self.vpn_indicator.setVisible(softether_server_present())

    def save_preferences(self, **changes) -> None:
        updated = self.prefs | changes
        _write_config(self.preferences, updated)
        self.prefs = updated

    def change_language(self) -> None:
        language = self.language_picker.currentData()
        try:
            self.save_preferences(language=language)
        except OSError as error:
            previous = read_config(self.preferences).get("language", "") if self.preferences.exists() else ""
            self.language_picker.blockSignals(True)
            self.language_picker.setCurrentIndex(self.language_picker.findData(previous))
            self.language_picker.blockSignals(False)
            QMessageBox.warning(self, self.text("app_language"), str(error))
            return
        self.locale.select(language)
        self.language_picker.setItemText(0, self.text("app_language_system"))
        for widget, key in self.labels:
            widget.setText(self.text(key))
        if self.screens.currentWidget() is self.status:
            self.status.setText(self.text(self.status_key))
        self.statusBar().clearMessage()
        self.update_menu_tooltip()
        self.update_vpn_indicator()
        self.transfer.refresh_text()

    def show_service_page(self, page) -> None:
        if self.service_page is page:
            return
        if self.service_page is not None:
            self.close_service_page(restore=False)
        else:
            self.drawer_was_open = self.menu_panel.isVisible()
        self.menu_panel.hide()
        self.toggle.setEnabled(False)
        self.service_page = page
        if self.screens.indexOf(page) == -1:
            self.screens.addWidget(page)
        self.screens.setCurrentWidget(page)

    def close_service_page(self, *, restore=True) -> None:
        page, self.service_page = self.service_page, None
        if page is None:
            return
        if page is self.transfer:
            self.transfer.dismiss_confirmation()
            if restore and self.setup_screen is not None:
                self.transfer.cancel()
        else:
            if isinstance(page, DiagnosticsPage):
                page.shutdown()
            self.screens.removeWidget(page)
            page.deleteLater()
        if restore:
            if self.setup_screen is not None:
                self.screens.setCurrentWidget(self.setup_screen)
            else:
                self.toggle.setEnabled(True)
                self.show_chat()
                self.menu_panel.setVisible(self.drawer_was_open)

    def show_transfer(self) -> None:
        self.show_service_page(self.transfer)

    def panel_header(self, title, close):
        header = QWidget()
        row = QHBoxLayout(header)
        row.setContentsMargins(0, 0, 0, 0)
        heading = QLabel(title)
        font = heading.font()
        font.setPointSize(font.pointSize() + 6)
        font.setBold(True)
        heading.setFont(font)
        row.addWidget(heading, 1)
        button = QToolButton(header)
        button.setObjectName("closeServicePanel")
        button.setIcon(self.style().standardIcon(QStyle.StandardPixmap.SP_TitleBarCloseButton))
        button.setAccessibleName(self.text("close_panel"))
        button.setToolTip(self.text("close_panel"))
        button.clicked.connect(close)
        row.addWidget(button)
        return header, heading

    def show_diagnostics(self) -> None:
        self.show_service_page(DiagnosticsPage(self))

    def show_about(self) -> None:
        from importlib.metadata import version

        page = QWidget(self)
        layout = QVBoxLayout(page)
        header, _ = self.panel_header(self.text("about_title"), self.close_service_page)
        layout.addWidget(header)
        layout.addWidget(QLabel(f"AI-Lamp Desktop\nNanoBot {version('nanobot-ai')}"))
        layout.addStretch()
        self.show_service_page(page)

    def export_agent(self) -> None:
        title = self.text("agent_export")
        filename, _ = QFileDialog.getSaveFileName(self, title, "agent.ailamp", "AI-Lamp (*.ailamp)")
        if not filename:
            return
        password, accepted = QInputDialog.getText(
            self, title, self.text("archive_password"), QLineEdit.EchoMode.Password
        )
        if not accepted:
            return
        if len(password) < 12:
            QMessageBox.warning(self, title, self.text("archive_password_short"))
            return
        try:
            export_agent(Path(filename), password, self.config)
            self.statusBar().showMessage(self.text("archive_exported"), 5000)
        except Exception as error:
            QMessageBox.warning(self, title, f"{self.text('archive_export_failed')}\n{error}")

    def import_agent(self) -> bool:
        filename, _ = QFileDialog.getOpenFileName(self, self.text("agent_import"))
        if not filename:
            return False
        archive = Path(filename)
        password = None
        try:
            if is_encrypted(archive):
                password, accepted = QInputDialog.getText(
                    self, self.text("agent_import"), self.text("archive_password"), QLineEdit.EchoMode.Password
                )
                if not accepted:
                    return False
            return self.install_archive(archive, password)
        except OSError as error:
            QMessageBox.warning(self, self.text("agent_import"), str(error))
            return False

    def install_archive(self, archive: Path, password: str | None, *, confirmed=False) -> bool:
        if self.importing or self.gateway_start is not None:
            return False
        stopped = False
        self.importing = True
        try:
            with prepare_import(archive, password, self.config) as install:
                if not confirmed:
                    answer = QMessageBox.question(
                        self, self.text("agent_import"),
                        self.text("archive_import_confirm"),
                        QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
                        QMessageBox.StandardButton.No,
                    )
                    if answer != QMessageBox.StandardButton.Yes:
                        return False
                with self.gateway.lock:
                    self.stop_gateway()
                    stopped = True
                    install()
                self.statusBar().showMessage(self.text("archive_imported"), 5000)
                return True
        except Exception as error:
            QMessageBox.warning(self, self.text("agent_import"), f"{self.text('archive_import_failed')}\n{error}")
            return False
        finally:
            self.importing = False
            if stopped and self.setup_screen is None:
                self.start_gateway()

    def log_startup(self, stage: str) -> None:
        if self.uses_webview2:
            try:
                with self.startup_log.open("a", encoding="utf-8") as log:
                    print(datetime.now().isoformat(timespec="milliseconds"), stage, file=log)
            except OSError:
                pass

    @staticmethod
    def bootstrap_ready(port: int) -> bool:
        connection = HTTPConnection("127.0.0.1", port, timeout=2)
        try:
            connection.request("GET", "/webui/bootstrap")
            with connection.getresponse() as response:
                return response.status == 200
        except (OSError, HTTPException):
            return False
        finally:
            connection.close()

    def check_ready(self) -> None:
        if self.probe is None:
            self.probe = self.gateway_worker.submit(self.bootstrap_ready, self.url.port())
            return
        if not self.probe.done():
            return
        probe, self.probe = self.probe, None
        if not probe.result():
            return
        self.poll.stop()
        self.deadline.stop()
        self.log_startup("WebUI bootstrap HTTP 200")
        self.statusBar().clearMessage()
        self.navigation_pending = True
        if self.service_page is None and self.setup_screen is None:
            self.show_chat()

    def show_chat(self) -> None:
        if self.navigation_pending:
            self.chat_screen = self.web
        self.screens.setCurrentWidget(self.chat_screen)
        if self.navigation_pending:
            self.navigation_pending = False
            self.deadline.start()
            self.log_startup("Browser navigation requested")
            self.web.load(self.url)

    def page_loaded(self, ok: bool) -> None:
        self.deadline.stop()
        self.log_startup(f"Page loaded: {ok}")
        if ok:
            self.chat_screen = self.web
            if self.setup_screen is None and self.service_page is None:
                self.screens.setCurrentWidget(self.web)
        else:
            self.status_key = "page_failed"
            self.status.setText(self.text(self.status_key))
            self.statusBar().showMessage(self.text(self.status_key))

    def show_setup(self, *, first_run=False) -> None:
        if self.setup_screen is not None or self.gateway_start is not None:
            return
        self.stop_probe()
        self.setup_screen = SetupScreen(self, first_run, self.finish_setup)
        self.toggle.setChecked(False)
        self.menu_panel.hide()
        self.toggle.setEnabled(False)
        self.screens.addWidget(self.setup_screen)
        self.screens.setCurrentWidget(self.setup_screen)
        if first_run and self.prefs.get("desktop_profile_pending"):
            self.setup_screen.profile_form()

    def finish_setup(self, action) -> None:
        screen = self.setup_screen
        if action == "receive":
            self.show_transfer()
            return
        if action == "import" and not self.import_agent():
            return
        if screen.first_run:
            try:
                self.save_preferences(desktop_intro_completed=True, desktop_profile_pending=False)
            except OSError as error:
                self.statusBar().showMessage(str(error))
        if self.service_page is not None:
            self.close_service_page(restore=False)
        self.setup_screen = None
        self.screens.removeWidget(screen)
        screen.shutdown()
        screen.deleteLater()
        self.toggle.setEnabled(True)
        self.show_chat()
        if screen.first_run or action == "saved" or self.chat_screen is self.status:
            self.start_gateway(restart=action == "saved")

    def complete_network_import(self) -> None:
        if self.setup_screen is not None and self.service_page is self.transfer:
            self.finish_setup("received")

    def startup_timed_out(self) -> None:
        self.log_startup("Startup timeout")
        self.show_gateway_failure()

    def show_gateway_failure(self) -> None:
        self.status_key = "gateway_failed"
        message = self.text(self.status_key)
        if self.screens.currentWidget() is self.status:
            self.status.setText(message)
        else:
            self.statusBar().showMessage(message)

    def stop_probe(self) -> None:
        self.poll.stop()
        self.deadline.stop()
        self.navigation_pending = False
        if self.probe is not None:
            probe, self.probe = self.probe, None
            probe.cancel()
    def stop_gateway(self) -> None:
        self.stop_probe()
        self.gateway.stop()

    def closeEvent(self, event) -> None:
        if self.setup_screen is not None:
            if self.setup_screen.task is not None:
                event.ignore()
                return
            self.setup_screen.shutdown()
        self.close_service_page(restore=False)
        self.transfer.shutdown()
        self.stop_probe()
        self.gateway_start_timer.stop()
        self.gateway_worker.shutdown(wait=False, cancel_futures=True)
        super().closeEvent(event)


def main() -> int:
    if sys.argv[1:2] == ["gateway"]:
        return gateway_command(sys.argv[2:])
    if sys.platform == "linux":
        # Qt WebEngine can lose its GPU surface when the dock and window resize together.
        os.environ.setdefault("QTWEBENGINE_CHROMIUM_FLAGS", "--disable-gpu")
    config_dir, data_dir = app_paths()
    preferences = config_dir / "desktop.json"
    try:
        if sys.platform == "win32":
            if not webview2_available():
                app = QApplication(sys.argv)
                locale = Localization(app)
                prefs = read_config(preferences) if preferences.exists() else {}
                locale.select(prefs.get("language", ""))
                QMessageBox.critical(None, "AI-Lamp", locale.text("browser_unavailable"))
                return 1
            initialize_webview2(data_dir)
    except (OSError, ValueError, TypeError) as error:
        app = QApplication(sys.argv)
        QMessageBox.critical(None, "AI-Lamp", str(error))
        return 1
    app = QApplication(sys.argv)
    try:
        config_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        # Advisory OS locks are released if the process exits or Windows reboots.
        # The old Qt PID marker is intentionally a different path.
        with FileLock(str(config_dir / WINDOW_LOCK), timeout=0):
            prefs = read_config(preferences) if preferences.exists() else {}
            if "graphics_mode" in prefs or "browser_engine" in prefs:
                prefs.pop("graphics_mode", None)
                prefs.pop("browser_engine", None)
                _write_config(preferences, prefs)
            config, web_port, health_port = prepare_config(config_dir, data_dir)
            seed_sessions(config)
            window = Window(config, data_dir, web_port, health_port)
            window.show()
            try:
                return app.exec()
            finally:
                delete(window.web)
                if window.web_profile is not None:
                    delete(window.web_profile)
    except Timeout as error:
        if Path(error.lock_file) != config_dir / WINDOW_LOCK:
            QMessageBox.critical(None, "AI-Lamp", str(error))
        else:
            locale = Localization(app)
            prefs = read_config(preferences) if preferences.exists() else {}
            locale.select(prefs.get("language", ""))
            QMessageBox.critical(None, "AI-Lamp", locale.text("already_open"))
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        QMessageBox.critical(None, "AI-Lamp", str(error))
    return 1


def gateway_command(args: list[str]) -> int:
    import argparse

    parser = argparse.ArgumentParser(prog="ailamp_desktop gateway")
    parser.add_argument("action", choices=("start", "stop", "status"))
    action = parser.parse_args(args).action
    config_dir, data_dir = app_paths()
    try:
        # Stop and status must still work when the current ports cannot be parsed.
        config = config_dir / "config.json"
        web_port = health_port = 0
        if action == "start":
            config, web_port, health_port = prepare_config(config_dir, data_dir)
            seed_sessions(config)
        gateway = Gateway(config, web_port, health_port)
        if action == "start":
            gateway.start()
        elif action == "stop":
            gateway.stop()
        status = gateway.status()
        print(f"NanoBot: {'running (PID ' + str(status.pid) + ')' if status.running else 'stopped'}")
        print(f"Log: {gateway.log}")
        return 0
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        print(error, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
