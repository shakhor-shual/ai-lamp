"""Browser selection and the Qt Widgets adapter for Windows WebView2."""

import os
import sys
from pathlib import Path

from PySide6.QtCore import QLibraryInfo, Signal
from PySide6.QtWidgets import QVBoxLayout, QWidget

_RUNTIME_KEY = r"Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"


def webview2_available() -> bool:
    if sys.platform != "win32":
        return False

    import winreg

    try:
        from PySide6 import QtWebView  # noqa: F401
    except ImportError:
        return False

    plugins = Path(QLibraryInfo.path(QLibraryInfo.LibraryPath.PluginsPath))
    if not (plugins / "webview" / "qtwebview_webview2.dll").is_file():
        return False

    for hive, view in (
        (winreg.HKEY_CURRENT_USER, 0),
        (winreg.HKEY_LOCAL_MACHINE, winreg.KEY_WOW64_32KEY),
    ):
        try:
            with winreg.OpenKey(hive, _RUNTIME_KEY, 0, winreg.KEY_READ | view) as key:
                version, _ = winreg.QueryValueEx(key, "pv")
            if isinstance(version, str) and any(int(part) for part in version.split(".")):
                return True
        except (OSError, ValueError):
            continue
    return False


def initialize_webview2(data: Path) -> None:
    from PySide6.QtWebView import QtWebView

    os.environ["QT_WEBVIEW_PLUGIN"] = "webview2"
    os.environ["WEBVIEW2_USER_DATA_FOLDER"] = str(data / "webview2-profile")
    QtWebView.initialize()


class WebView2Widget(QWidget):
    loadFinished = Signal(bool)

    def __init__(self, parent):
        super().__init__(parent)
        self.view = None

    def create_view(self):
        from PySide6.QtWebView import QWebView, QWebViewLoadingInfo

        self.view = QWebView()
        self.status = QWebViewLoadingInfo.LoadStatus
        container = QWidget.createWindowContainer(self.view, self)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(container)
        self.view.loadingChanged.connect(self.loading_changed)

    def loading_changed(self, info):
        status = info.status()
        if status in (self.status.Succeeded, self.status.Failed):
            self.loadFinished.emit(status == self.status.Succeeded)

    def load(self, url):
        if self.view is None:
            self.create_view()
        self.view.setUrl(url)

    def reload(self):
        if self.view is not None:
            self.view.reload()
