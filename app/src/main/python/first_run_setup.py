"""Install the personalized bootstrap prompts for a new Android agent."""

import json
import re
import sqlite3
from contextlib import closing
from hashlib import sha256

from agent_profile import edit_profile
from model_setup import read_asset_text
from nanobot.utils.file_io import write_text_atomic
from nanobot.utils.helpers import load_bundled_template

_ANONYMOUS_USER = {
    "en": "User", "ru": "Пользователь", "pl": "Użytkownik",
    "de": "Nutzer", "fr": "Utilisateur", "es": "Usuario", "el": "Χρήστης",
}
_PLACEHOLDER = re.compile(r"{{(\w+)}}")


def personalize(workspace, database, config_path, fields, *, read_asset=read_asset_text,
                preserve_edits=False, avatar_action="keep", avatar=None):
    user = " ".join(fields["user_name"].split())
    assistant = " ".join(fields["agent_name"].split())
    language = fields["agent_language"]
    template_locale = fields["template_locale"]
    gender = fields["agent_gender"]
    if template_locale not in _ANONYMOUS_USER or gender not in (None, "female", "male"):
        raise ValueError("Invalid personalization selection")

    config = json.loads(config_path.read_text(encoding="utf-8"))
    defaults = config.setdefault("agents", {}).setdefault("defaults", {})
    name = assistant or defaults.get("botName") or defaults.get("bot_name") or "NanoBot"
    styles = json.loads(read_asset("prompt_templates/speech_styles.json"))
    values = {
        "assistant_name": name,
        "user_name": user or _ANONYMOUS_USER[template_locale],
        "speech_style": styles[template_locale].get(gender, ""),
        "dialogue_language": fields["language_label"],
    }

    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
        recorded = db.execute("SELECT value FROM alamp_meta WHERE key='personalized_prompt_digests'").fetchone()
    previous_digests = json.loads(recorded[0]) if recorded else {}
    updates = {}
    digests = {}
    for filename in ("AGENTS.md", "USER.md", "SOUL.md"):
        path = workspace / filename
        if preserve_edits and (path.exists() or path.is_symlink()):
            if path.is_symlink():
                continue
            current = path.read_text(encoding="utf-8")
            digest = sha256(current.encode("utf-8")).hexdigest()
            if digest != previous_digests.get(filename) and current != load_bundled_template(filename):
                continue
        text = read_asset(f"prompt_templates/{template_locale}/{filename}")
        if not values["speech_style"]:
            text = text.replace("{{speech_style}} ", "")
        rendered = _PLACEHOLDER.sub(lambda match: values[match.group(1)], text)
        updates[path] = rendered
        digests[filename] = sha256(rendered.encode("utf-8")).hexdigest()
    if assistant:
        defaults.pop("bot_name", None)
        defaults["botName"] = assistant
        updates[config_path] = json.dumps(config, ensure_ascii=False, indent=2) + "\n"

    workspace.mkdir(parents=True, exist_ok=True)
    originals = {path: path.read_text(encoding="utf-8") if path.exists() else None for path in updates}
    written = []
    try:
        for path, text in updates.items():
            write_text_atomic(path, text)
            written.append(path)
        return edit_profile(database, "save", {
            "user_name": user or None,
            "agent_name": assistant or None,
            "agent_gender": gender,
            "agent_language": language,
        }, avatar_action, avatar, prompt_digests=json.dumps(digests))
    except Exception:
        for path in reversed(written):
            previous = originals[path]
            if previous is None:
                path.unlink(missing_ok=True)
            else:
                write_text_atomic(path, previous)
        raise
