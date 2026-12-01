"""Общие правила подготовки текста для чанкинга и раскрытия памяти."""

import json
import re

# ─── Очистка текста ────────────────────────────────────────────────────
_MD = re.compile(r"[*_`#]{1,3}|!?\[[^\]]*\]\([^)]*\)|<[^>]+>")
_WS = re.compile(r"[ \t]{2,}")
_EOL = re.compile(r"\n{3,}")
_STT = re.compile(
    r"^(user talked via voice recognition[^\n]*|\[\d{2}:\d{2}(:\d{2})?[^\]]*\])\s*",
    re.I,
)
_CODE_LIKE = re.compile(
    r"^(def |class |import |from |#!/|# |```|SELECT |CREATE |ALTER |INSERT |UPDATE |DELETE |TRUNCATE )",
    re.M,
)


def clean_text(raw: str) -> str:
    """Очищает текст от markdown-разметки и лишних пробелов."""
    if not raw:
        return ""
    t = raw.replace("\r\n", "\n").replace("\r", "\n")
    t = _MD.sub("", t)
    t = _STT.sub("", t)
    t = _WS.sub(" ", t)
    t = _EOL.sub("\n\n", t)
    t = t.encode("utf-8", errors="replace").decode("utf-8")
    return t.strip()


def looks_like_code(text: str) -> bool:
    return bool(_CODE_LIKE.search(text))


def looks_like_system_prompt(text: str) -> bool:
    return bool(
        re.search(
            r"(AGENTS\.md|SOUL\.md|USER\.md|SYSTEM_PROMPT|role\s*=\s*['\"]system['\"])",
            text,
            re.I,
        )
    )


# ─── Фильтр сообщений ──────────────────────────────────────────────────
_TOOL_ALLOWLIST = {"web_search", "web_fetch", "read_file", "exec"}


def _tool_ok(extra: dict) -> bool:
    name = extra.get("name", "")
    return name in _TOOL_ALLOWLIST


def passes_filter(role: str, content: str, extra: dict, is_short_user: bool = False, next_is_assistant: bool = False) -> bool:
    """Проверяет, нужно ли включать сообщение в чанки."""
    if role in ("user", "assistant"):
        return True
    if role == "tool":
        if not _tool_ok(extra):
            return False
        name = extra.get("name")
        if name == "read_file" and (looks_like_code(content) or looks_like_system_prompt(content)):
            return False
        return True
    return False


def get_selector(msg: dict) -> str:
    """Возвращает префикс для роли сообщения."""
    role = msg.get("role")
    extra = msg.get("extra") or {}
    if role == "user":
        return "мне сказали: "
    if role == "assistant":
        return "я подумала и ответила: "
    if role == "tool":
        name = extra.get("name")
        if name == "read_file":
            return "я прочла: "
        if name in ("web_search", "web_fetch"):
            return "я нашла в интернете: "
    return ""


def prepare_message_text(msg: dict) -> str:
    """Готовит текст реплики по правилам чанкинга перед нарезкой окна."""
    text = clean_text(msg.get("content") or "")
    if msg.get("role") == "assistant":
        extra = msg.get("extra") or {}
        raw_reasoning = extra.get("reasoning_content") or extra.get("thinking")
        reasoning = clean_text(raw_reasoning) if isinstance(raw_reasoning, str) else ""
        if reasoning:
            text = f"{text}\n\n[мои размышления]\n{reasoning}" if text else f"[мои размышления]\n{reasoning}"
    return text


def parse_message_extra(raw: str | None) -> dict:
    try:
        extra = json.loads(raw) if raw else {}
    except (ValueError, TypeError):
        return {}
    return extra if isinstance(extra, dict) else {}
