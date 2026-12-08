"""Verify the bundled interpreter and native modules before making the installer."""

import importlib.util
import sqlite3
import sys
from pathlib import Path

from PIL import Image
from PySide6.QtCore import QLibraryInfo
from PySide6.QtWebView import QWebView
from sqlite_vec import loadable_path
from ailamp_desktop import __main__


def main():
    if sys.platform == "win32":
        assert QWebView is not None
        plugins = Path(QLibraryInfo.path(QLibraryInfo.LibraryPath.PluginsPath))
        assert (plugins / "webview" / "qtwebview_webview2.dll").is_file()
        assert importlib.util.find_spec("PySide6.QtWebEngineCore") is None
    with sqlite3.connect(":memory:") as database:
        database.enable_load_extension(True)
        database.load_extension(loadable_path())
        assert database.execute("SELECT vec_version()").fetchone()[0]
    icon = Path(__main__.__file__).parent / "assets" / "ai-lamp.png"
    with Image.open(icon) as source:
        source.save(
            Path.cwd().parent / "AI-Lamp.ico",
            sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)],
        )


if __name__ == "__main__":
    main()
