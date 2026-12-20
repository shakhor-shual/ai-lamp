"""Native, in-window setup backed by the Android model and profile helpers."""

import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import urlencode

from PySide6.QtCore import QLocale, QTimer, Qt, QUrl
from PySide6.QtGui import QDesktopServices, QPixmap
from PySide6.QtWidgets import (
    QApplication, QCheckBox, QComboBox, QFileDialog, QFormLayout, QFrame, QHBoxLayout, QLabel, QLineEdit,
    QListWidget, QListWidgetItem, QPushButton, QScrollArea, QVBoxLayout, QWidget,
)

from . import bundle  # Registers the shared Android Python modules.
from .localization import LANGUAGES
from .paths import read_config, session_paths
from first_run_setup import personalize
from model_setup import provider_options_for_config, run_setup_for_path

ASSETS = Path(__file__).resolve().parents[2] / "app/src/main/assets"
NANOBOT = "https://github.com/HKUDS/nanobot"
AI_LAMP = "https://github.com/shakhor-shual/ai-lamp"
ERROR_LABELS = {
    "address": "model_setup_bad_address", "key": "model_setup_bad_key",
    "catalog_key": "model_setup_bad_key", "model": "model_setup_missing_model",
    "catalog": "model_setup_no_catalog", "connection": "model_setup_connection",
    "timeout": "model_setup_timeout", "changed": "model_setup_changed",
    "empty_reply": "model_setup_empty_reply", "provider_conflict": "connected_models_provider_conflict",
}


class SetupScreen(QWidget):
    def __init__(self, window, first_run, finished):
        super().__init__(window)
        self.window = window
        self.text = window.text
        self.first_run = first_run
        self.finished = finished
        self.template = (ASSETS / "config_template.json").read_text(encoding="utf-8")
        self.pool = ThreadPoolExecutor(max_workers=1)
        self.task = None
        self.timer = QTimer(self, interval=100)
        self.timer.timeout.connect(self.complete)
        self.model_draft = None
        self.profile_draft = None
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        header, _ = window.panel_header(
            self.text("wizard_title" if first_run else "model_setup_title"),
            lambda: self.finished("saved" if window.prefs.get("desktop_profile_pending") else "later"),
        )
        header.layout().setContentsMargins(24, 12, 24, 0)
        layout.addWidget(header)
        self.scroll = QScrollArea()
        self.scroll.setWidgetResizable(True)
        self.scroll.setFrameShape(QFrame.Shape.NoFrame)
        layout.addWidget(self.scroll, 1)
        footer = QWidget()
        footer.setMaximumWidth(740)
        footer_layout = QVBoxLayout(footer)
        footer_layout.setContentsMargins(36, 8, 36, 20)
        line = QFrame()
        line.setFrameShape(QFrame.Shape.HLine)
        footer_layout.addWidget(line)
        self.navigation = QHBoxLayout()
        footer_layout.addLayout(self.navigation)
        self.progress = QLabel(alignment=Qt.AlignmentFlag.AlignCenter)
        footer_layout.addWidget(self.progress)
        footer_row = QHBoxLayout()
        footer_row.addStretch()
        footer_row.addWidget(footer, 12)
        footer_row.addStretch()
        layout.addLayout(footer_row)
        if first_run:
            self.welcome()
        else:
            self.connection_help()

    def page(self, title, step, *, back=None, advance=None, advance_label="wizard_next", later=None):
        content = QWidget()
        outer = QHBoxLayout(content)
        column = QWidget()
        column.setMaximumWidth(740)
        outer.addStretch()
        outer.addWidget(column, 12)
        outer.addStretch()
        self.body = QVBoxLayout(column)
        self.body.setContentsMargins(36, 24, 36, 24)
        heading = QLabel(self.text(title))
        heading.setWordWrap(True)
        font = heading.font()
        font.setPointSize(font.pointSize() + 8)
        font.setBold(True)
        heading.setFont(font)
        self.body.addWidget(heading)
        self.scroll.setWidget(content)
        while self.navigation.count():
            item = self.navigation.takeAt(0)
            if button := item.widget():
                button.deleteLater()
        if back is not None:
            self.nav_button("intro_back", back)
        self.navigation.addStretch()
        if later is not None:
            self.nav_button("model_setup_later", lambda: self.finished(later))
        if advance is not None:
            self.nav_button(advance_label, advance)
        number, total = (step, 6) if self.first_run else (step - 3, 2)
        self.progress.setText(self.text("intro_page").replace("%1$d", str(number)).replace("%2$d", str(total)))

    def nav_button(self, key, callback):
        button = QPushButton(self.text(key))
        button.clicked.connect(callback)
        self.navigation.addWidget(button)

    def label(self, key):
        label = QLabel(self.text(key))
        label.setWordWrap(True)
        self.body.addWidget(label)

    def button(self, key, callback):
        button = QPushButton(self.text(key))
        button.clicked.connect(callback)
        self.body.addWidget(button)
        return button

    def link(self, key, url):
        def open_link():
            if not QDesktopServices.openUrl(QUrl(url)):
                self.window.statusBar().showMessage(self.text("intro_api_key_browser_missing"))

        self.button(key, open_link)

    def google_help(self, label, query_key, *projects):
        query = self.text(query_key)
        for index, project in enumerate(projects, 1):
            query = query.replace(f"%{index}$s", project)
        self.link(label, "https://www.google.com/search?" + urlencode({"q": query}))

    def welcome(self):
        self.page("intro_welcome", 1, advance=self.menu_guide)
        logo = QLabel()
        logo.setPixmap(QPixmap(str(self.window.icon_path)).scaled(
            72, 72, Qt.AspectRatioMode.KeepAspectRatio, Qt.TransformationMode.SmoothTransformation
        ))
        self.body.addWidget(logo)
        self.label("desktop_intro_body")
        self.google_help("intro_nanobot_help", "desktop_intro_nanobot_query", NANOBOT, AI_LAMP)
        self.body.addStretch()

    def menu_guide(self):
        self.page("intro_menu", 2, back=self.welcome, advance=self.begin)
        self.label("desktop_intro_body")
        for title, description in (
            ("agent_management_title", "intro_menu_agent"),
            ("service_diagnostics_title", "intro_menu_diagnostics"),
            ("about_title", "intro_menu_about"),
        ):
            heading = QLabel(self.text(title))
            heading.setWordWrap(True)
            font = heading.font()
            font.setBold(True)
            heading.setFont(font)
            self.body.addWidget(heading)
            self.label(description)
        self.body.addStretch()

    def begin(self):
        self.page("intro_begin", 3, back=self.menu_guide, advance=self.connection_help, later="later")
        self.label("intro_begin_body")
        self.button("intro_import_agent", lambda: self.finished("import"))
        self.button("intro_receive_agent", lambda: self.finished("receive"))
        self.body.addStretch()

    def connection_help(self):
        self.page("intro_api_key_title", 4,
                  back=self.begin if self.first_run else lambda: self.finished("cancel"),
                  advance=self.model_form, later="later")
        self.label("intro_api_key_body")
        self.link("intro_api_key_openrouter", "https://openrouter.ai/settings/keys")
        self.google_help("intro_api_key_help", "desktop_intro_api_key_query", AI_LAMP)
        self.body.addStretch()

    def model_form(self):
        self.page("chat_model_setup_title", 5, back=self.model_back,
                  advance=lambda: self.submit("save"), advance_label="model_setup_save",
                  later="saved" if self.window.prefs.get("desktop_profile_pending") else "later")
        self.label("wizard_model_hint")
        self.options = json.loads(provider_options_for_config(self.template, read_config(self.window.config)))
        form = QFormLayout()
        self.body.addLayout(form)
        self.provider = QComboBox()
        for option in self.options:
            name = self.text("model_setup_custom") if option["id"] == "custom" else option["label"]
            self.provider.addItem(name, option)
        form.addRow(self.text("model_setup_provider"), self.provider)
        self.address = QLineEdit()
        form.addRow(self.text("model_setup_address"), self.address)
        self.key = QLineEdit()
        self.key.setEchoMode(QLineEdit.EchoMode.Password)
        form.addRow(self.text("model_setup_key"), self.key)
        self.reuse = QCheckBox(self.text("model_setup_reuse_key"))
        self.reuse.setChecked(True)
        self.body.addWidget(self.reuse)
        self.paste = self.button("model_setup_paste", lambda: self.key.setText(QApplication.clipboard().text().strip()))
        self.file = self.button("model_setup_import_key", self.import_key)
        self.button("model_setup_catalog", lambda: self.submit("catalog"))
        self.search = QLineEdit()
        self.search.setPlaceholderText(self.text("model_setup_search_models"))
        self.catalog = QListWidget()
        self.body.addWidget(self.search)
        self.body.addWidget(self.catalog)
        self.search.hide()
        self.catalog.hide()
        self.search.textChanged.connect(self.filter_catalog)
        self.catalog.itemClicked.connect(lambda item: self.model.setText(item.data(Qt.ItemDataRole.UserRole)))
        self.model = QLineEdit()
        self.model.setPlaceholderText(self.text("model_setup_model"))
        self.body.addWidget(self.model)
        self.status = QLabel()
        self.status.setWordWrap(True)
        self.body.addWidget(self.status)
        self.unverified = self.button("model_setup_save_unverified", lambda: self.submit("save_unverified"))
        self.unverified.hide()
        self.provider.currentIndexChanged.connect(self.provider_changed)
        self.address.textChanged.connect(self.update_key)
        self.reuse.toggled.connect(self.update_key)
        for field in (self.address, self.key, self.model):
            field.textChanged.connect(self.unverified.hide)
        self.provider_changed()
        if self.model_draft is not None:
            index, address, key, model, reuse = self.model_draft
            self.provider.setCurrentIndex(index)
            self.address.setText(address)
            self.key.setText(key)
            self.model.setText(model)
            self.reuse.setChecked(reuse)

    def save_model_draft(self):
        self.model_draft = (
            self.provider.currentIndex(), self.address.text(), self.key.text(),
            self.model.text(), self.reuse.isChecked(),
        )

    def model_back(self):
        self.save_model_draft()
        self.connection_help()

    def provider_changed(self):
        option = self.provider.currentData()
        self.address.setText(option["base"])
        self.model.setPlaceholderText(self.text(
            "wizard_model_default" if option["id"] == "custom" else "model_setup_model"
        ))
        self.key.clear()
        self.model.clear()
        self.reuse.setChecked(True)
        self.search.hide()
        self.catalog.hide()
        self.status.clear()
        self.update_key()

    def update_key(self):
        option = self.provider.currentData()
        available = option["savedKey"] and self.address.text().strip().rstrip("/") == option["base"].rstrip("/")
        self.reuse.setVisible(available)
        for widget in (self.key, self.paste, self.file):
            widget.setVisible(not (available and self.reuse.isChecked()))

    def import_key(self):
        path, _ = QFileDialog.getOpenFileName(self, self.text("model_setup_import_key"))
        if not path:
            return
        try:
            with open(path, encoding="utf-8-sig") as file:
                value = file.read(4097).strip()
            if not value or len(value) > 4096 or any(char.isspace() for char in value):
                raise ValueError
        except (OSError, ValueError):
            self.status.setText(self.text("model_setup_bad_key_file"))
        else:
            self.key.setText(value)

    def submit(self, operation):
        secret = self.key.text().strip() if self.key.isVisible() else ""
        if self.reuse.isVisible() and not self.reuse.isChecked() and not secret:
            self.status.setText(self.text("model_setup_bad_key"))
            return
        self.unverified.hide()
        self.status.setText(self.text("model_setup_wait"))
        provider = self.provider.currentData()["id"]
        model = self.model.text().strip()
        if provider == "custom" and not model and operation != "catalog":
            model = "default"
        self.run(self.model_result, run_setup_for_path, self.window.config, self.template,
                 operation, provider, self.address.text().strip(), secret, model, activate=True)

    def filter_catalog(self, search):
        for index in range(self.catalog.count()):
            item = self.catalog.item(index)
            item.setHidden(search.casefold() not in item.text().casefold())

    def model_result(self, value):
        result = json.loads(value) if value is not None else {"error": "request"}
        if error := result.get("error"):
            code = result.get("http", 0)
            label = "model_setup_bad_key" if code in (401, 403) else ERROR_LABELS.get(error)
            message = self.text(label or ("model_setup_http" if code else "model_setup_failed"))
            self.status.setText(message.replace("%1$d", str(code)))
            self.unverified.setVisible(bool(result.get("canSave")))
        elif models := result.get("models"):
            self.status.clear()
            self.catalog.clear()
            for model in models:
                item = QListWidgetItem(f"{model['label']} · {model['id']}")
                item.setData(Qt.ItemDataRole.UserRole, model["id"])
                self.catalog.addItem(item)
            self.search.clear()
            self.search.show()
            self.catalog.show()
            self.search.setFocus()
        elif self.first_run:
            self.save_model_draft()
            try:
                self.window.save_preferences(desktop_profile_pending=True)
            except OSError as error:
                self.window.statusBar().showMessage(str(error))
            self.profile_form()
        else:
            self.finished("saved")

    def profile_form(self):
        self.page("intro_personalize", 6, back=self.profile_back,
                  advance=self.save_profile, advance_label="intro_save_start", later="saved")
        form = QFormLayout()
        self.body.addLayout(form)
        self.user_name, self.agent_name = QLineEdit(), QLineEdit()
        for key, field in (("intro_user_name", self.user_name), ("intro_assistant_name", self.agent_name)):
            field.setMaxLength(120)
            form.addRow(self.text(key), field)
        self.gender = QComboBox()
        self.gender.addItem("—", None)
        self.gender.addItem(self.text("profile_gender_male"), "male")
        self.gender.addItem(self.text("profile_gender_female"), "female")
        form.addRow(self.text("intro_speech_form"), self.gender)
        self.reply_language = QComboBox()
        system = QLocale.system()
        self.reply_language.addItem(self.text("app_language_system"), system.bcp47Name())
        languages = {locale.bcp47Name(): locale.nativeLanguageName()
                     for locale in QLocale.matchingLocales(
                         QLocale.Language.AnyLanguage, QLocale.Script.AnyScript, QLocale.Country.AnyCountry
                     ) if locale.nativeLanguageName()}
        for name, code in sorted((name, code) for code, name in languages.items() if "-" not in code):
            self.reply_language.addItem(name, code)
        form.addRow(self.text("profile_language"), self.reply_language)
        self.label("profile_language_warning")
        self.status = QLabel()
        self.body.addWidget(self.status)
        self.body.addStretch()
        if self.profile_draft is not None:
            user, agent, gender, language = self.profile_draft
            self.user_name.setText(user)
            self.agent_name.setText(agent)
            self.gender.setCurrentIndex(gender)
            self.reply_language.setCurrentIndex(language)

    def profile_back(self):
        self.profile_draft = (
            self.user_name.text(), self.agent_name.text(), self.gender.currentIndex(),
            self.reply_language.currentIndex(),
        )
        self.model_form()

    def save_profile(self):
        language = self.reply_language.currentData()
        locale = language.split("-")[0]
        template = locale if locale in LANGUAGES else "en"
        fields = {
            "user_name": self.user_name.text(), "agent_name": self.agent_name.text(),
            "agent_gender": self.gender.currentData(), "agent_language": language,
            "template_locale": template,
            "language_label": QLocale(language).nativeLanguageName() or language,
        }
        self.status.setText(self.text("profile_loading"))
        self.run(self.profile_result, self.personalize, fields)

    def personalize(self, fields):
        workspace, database = session_paths(self.window.config)
        personalize(workspace, database, self.window.config, fields,
                    read_asset=lambda name: (ASSETS / name).read_text(encoding="utf-8"))
        return True

    def profile_result(self, value):
        if value:
            self.finished("saved")
        else:
            self.status.setText(self.text("intro_profile_failed"))

    def run(self, callback, operation, *args, **kwargs):
        self.setEnabled(False)
        self.callback = callback
        self.task = self.pool.submit(operation, *args, **kwargs)
        self.timer.start()

    def complete(self):
        if not self.task.done():
            return
        self.timer.stop()
        try:
            value = self.task.result()
        except Exception:
            value = None
        self.task = None
        self.setEnabled(True)
        self.callback(value)

    def shutdown(self):
        self.timer.stop()
        self.pool.shutdown(wait=False, cancel_futures=True)
