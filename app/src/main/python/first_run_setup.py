"""Install the personalized bootstrap prompts for a new Android agent."""

import json
import re

from agent_profile import edit_profile
from model_setup import read_asset_text
from nanobot.utils.file_io import write_text_atomic

_ANONYMOUS_USER = {
    "en": "User", "ru": "Пользователь", "pl": "Użytkownik",
    "de": "Nutzer", "fr": "Utilisateur", "es": "Usuario", "el": "Χρήστης",
}
_PLACEHOLDER = re.compile(r"{{(\w+)}}")


def personalize(workspace, database, config_path, fields, *, read_asset=read_asset_text):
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

    updates = {}
    for filename in ("AGENTS.md", "USER.md", "SOUL.md"):
        text = read_asset(f"prompt_templates/{template_locale}/{filename}")
        if not values["speech_style"]:
            text = text.replace("{{speech_style}} ", "")
        updates[workspace / filename] = _PLACEHOLDER.sub(
            lambda match: values[match.group(1)], text,
        )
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
        edit_profile(database, "save", {
            "user_name": user or None,
            "agent_name": assistant or None,
            "agent_gender": gender,
            "agent_language": language,
        }, "keep", None)
    except Exception:
        for path in reversed(written):
            previous = originals[path]
            if previous is None:
                path.unlink(missing_ok=True)
            else:
                write_text_atomic(path, previous)
        raise
