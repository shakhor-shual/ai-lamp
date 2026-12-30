"""Optional, local voice introductions using exported weights and a short chat cache."""
from collections import OrderedDict, deque
from contextlib import closing
from copy import copy, deepcopy
import json
import logging
from pathlib import Path
import random
import re
import sqlite3
import threading

from reaction_prototype import LanguageRules, ReactionEngine, load_weights, primary_language, validate_style_version
from voice_pack_store import enabled_for, installed_model
from voice_weight_store import installed_path

LOG = logging.getLogger(__name__)
_ASSETS = None  # Test override; Android extracts the package on first import.
_LOCK = threading.Lock()
_MODELS = {}
_MODEL_FILES = {}
_STYLES = {}
_SESSIONS = OrderedDict()
_CHAT_ID = re.compile(r"[A-Za-z0-9_:-]{1,64}")
_CONTINUE_PROMPT = "Продолжи ответ после уже произнесённой фразы. Не повторяй её."
_INTRO_MARKER = re.compile(
    r"(?:\n\n" + re.escape(_CONTINUE_PROMPT) + r")?\n\n\[Я уже сказал(?:а)?: «[^\n]*?»\]\s*$"
)
_LIMIT = 12


def _text(record):
    role, content = record.get("role"), record.get("content")
    if (role not in {"user", "assistant"} or not isinstance(content, str)
            or record.get("_command") or record.get("_summary_checkpoint")
            or record.get("tool_calls")
            or content == "Continue the active task from the working-memory checkpoint above."):
        return None
    content = _INTRO_MARKER.sub("", content).strip()
    return (role, content[-4000:]) if content else None


def _recent(database, chat_id):
    """Read the bounded, committed tail only when opening a chat."""
    if not _CHAT_ID.fullmatch(chat_id):
        raise ValueError("Invalid voice chat id")
    uri = Path(database).resolve().as_uri() + "?mode=ro"
    recent = []
    with closing(sqlite3.connect(uri, uri=True, timeout=0.05)) as db:
        for record, in db.execute(
            "SELECT record FROM messages WHERE session_key=? ORDER BY position DESC LIMIT 64",
            ("websocket:" + chat_id,),
        ):
            item = _text(json.loads(record))
            if item:
                recent.append(item)
                if len(recent) >= _LIMIT:
                    break
    return list(reversed(recent))


def _style(workspace, model):
    workspace = Path(workspace)
    language = model.rules.language
    pack = getattr(model, "installed_pack", False) and enabled_for(workspace, language)
    source = workspace / "MyStyle.json"
    stat = source.stat()
    prompt = workspace / "AGENTS.md"
    stamp = stat.st_mtime_ns, stat.st_size, None if pack else prompt.stat().st_mtime_ns
    key = workspace, language, pack
    if key in _STYLES and _STYLES[key][0] == stamp:
        return _STYLES[key][1]
    data = json.loads(source.read_text(encoding="utf-8"))
    validate_style_version(data)
    marker = model.rules.format_intro("{phrase}", data.get("speakerGender", "female")).split(" «", 1)[0]
    if not pack and marker not in prompt.read_text(encoding="utf-8"):
        raise ValueError("Agent does not advertise voice continuation")
    if primary_language(data.get("language")) != language:
        raise ValueError("Voice bank language mismatch")
    phrases = [p for group in data["phrases"].values() for p in group]
    if not phrases or not any(p.get("ranking", {}).get("fallback") for p in phrases):
        raise ValueError("Voice bank has no ranked fallback")
    for p in phrases:
        if (not isinstance(p.get("text"), str) or not p["text"].strip()
                or not isinstance(p.get("tone"), str)
                or type(p.get("estimatedSeconds")) is not int or p["estimatedSeconds"] < 1
                or not isinstance(p.get("ranking", {}), dict)):
            raise ValueError("Invalid voice bank entry")
    _STYLES[key] = stamp, data
    return data


class _Chat:
    def __init__(self, engine):
        self.engine = engine
        self.turns = deque(maxlen=_LIMIT)

    def context(self):
        user = next((text for role, text in reversed(self.turns) if role == "user"), "")
        assistant = self.turns[-1][1] if self.turns and self.turns[-1][0] == "assistant" else ""
        return user, assistant

    def observe(self, text, spoken=""):
        self.engine.react(text, *self.context(), remember=False)
        if spoken:
            self.engine.remember_introduction(spoken)
        self.turns.append(("user", text[-4000:]))


def _new_chat(workspace, language):
    model = _MODELS[language]
    return _Chat(ReactionEngine(model, _style(workspace, model), random.Random()))


def _key(workspace, database, chat_id, language):
    return Path(workspace), Path(database), chat_id, language


def _remember(key, chat):
    _SESSIONS[key] = chat
    _SESSIONS.move_to_end(key)
    while len(_SESSIONS) > 8:
        _SESSIONS.popitem(last=False)


def warm(workspace, database, chat_id, language, weights_directory=None):
    try:
        lang = primary_language(language)
        with _LOCK:
            pack_dir = Path(weights_directory).parent / "voice-language-packs" if weights_directory else None
            package = installed_model(pack_dir, lang)
            path, rules_path = package or (installed_path(weights_directory, lang), None)
            if path is None and lang == "ru":
                asset_dir = _ASSETS
                if asset_dir is None:
                    # Chaquopy extracts non-Python files when their package is imported.
                    import voice_reaction_assets
                    asset_dir = Path(voice_reaction_assets.__file__).parent
                bundled = asset_dir / "lana-weights.ru.v2.json.gz"
                if bundled.is_file():
                    path = bundled
            if path is None:
                _MODELS.pop(lang, None)
                _MODEL_FILES.pop(lang, None)
                return False
            stat = path.stat()
            identity = path, stat.st_mtime_ns, stat.st_size, rules_path
            if lang not in _MODELS or identity != _MODEL_FILES.get(lang):
                _MODELS.pop(lang, None)
                rules = LanguageRules(rules_path) if rules_path else None
                model = load_weights(path, expected_language=lang, rules=rules)
                model.installed_pack = rules_path is not None
                _MODELS[lang] = model
                _MODEL_FILES[lang] = identity
            chat = _new_chat(workspace, lang)
            if chat_id:
                key = _key(workspace, database, chat_id, lang)
                # Reopening refreshes the window, including turns from the text UI.
                for role, text in _recent(database, chat_id):
                    if role == "user":
                        chat.observe(text)
                    else:
                        chat.turns.append((role, text))
                _remember(key, chat)
            return True
    except Exception as exc:
        LOG.warning("Voice warmup unavailable: %s", type(exc).__name__)
        return False


def prepare_turn(workspace, database, chat_id, message, language):
    if not _LOCK.acquire(blocking=False):
        return None
    try:
        lang = primary_language(language)
        if lang not in _MODELS:
            return None
        current = _SESSIONS.get(_key(workspace, database, chat_id, lang)) if chat_id else _new_chat(workspace, lang)
        if (current is None or current.engine.classifier is not _MODELS[lang]
                or current.engine.style is not _style(workspace, current.engine.classifier)):
            return None
        preview = copy(current.engine)
        preview.rng = copy(preview.rng)
        preview.state = deepcopy(preview.state)
        preview.subject_memory = deepcopy(preview.subject_memory)
        preview.recent = preview.recent.copy()
        result = preview.react(message, *current.context())
        annotated = result["annotated"]
        if current.engine.classifier.installed_pack and enabled_for(workspace, lang):
            annotated = message + "\n\n" + _CONTINUE_PROMPT + annotated[len(message):]
        return result["introduction"], annotated
    except Exception as exc:
        LOG.debug("Voice introduction unavailable: %s", type(exc).__name__)
        return None
    finally:
        _LOCK.release()


def complete_turn(workspace, database, chat_id, new_chat, message, reply, spoken, language):
    try:
        lang = primary_language(language)
        if not _CHAT_ID.fullmatch(chat_id):
            return
        with _LOCK:
            key = _key(workspace, database, chat_id, lang)
            chat = _SESSIONS.get(key)
            if chat is None:
                if not new_chat or lang not in _MODELS:
                    return
                chat = _new_chat(workspace, lang)
            chat.observe(message, spoken)
            chat.turns.append(("assistant", reply.strip()[-4000:]))
            _remember(key, chat)
    except Exception as exc:
        LOG.debug("Voice context unavailable: %s", type(exc).__name__)
