"""Инструменты memory_recall / memory_recall_context для nanobot 0.4.1."""

from __future__ import annotations

import asyncio
import os
from pathlib import Path

from nanobot.agent.tools.base import Tool

from .search import memory_recall, memory_recall_sync, memory_recall_context, SearchResult

_CHUNK_PREFIXES = (
    "мне сказали: ", "я подумала и ответила: ", "я прочла: ", "я нашла в интернете: ",
)
_MIN_CHUNK_OVERLAP = 32


def _reference(result: SearchResult) -> str:
    if result.source != "chunk":
        return f"[memory_id={result.source_id}]"
    reference = f"[chunk_id={result.source_id}]"
    if result.memory_id_from is not None and result.memory_id_to is not None:
        reference += f" [memory_id_from={result.memory_id_from}, memory_id_to={result.memory_id_to}]"
    return reference


def _fmt_results(results: list[SearchResult], query: str, mode_info: str = "") -> str:
    """Форматирует результаты поиска в читаемый текст."""
    if not results:
        return f"По запросу «{query}» ничего не найдено."

    lines = [f"Найдено по запросу «{query}»:\n"]

    # Показываем режим поиска
    if mode_info:
        lines.append(f"🔍 Режим: {mode_info}\n")

    # Группируем по сессиям
    current_session = None
    chunk_example = None
    memory_example = None
    for r in results:
        if r.kind == "separator":
            lines.append("")
            lines.append("───")
            lines.append("")
            continue

        # Заголовок сессии при смене
        if r.session_key and r.session_key != current_session:
            current_session = r.session_key
            # Извлекаем дату из первой записи сессии
            ses_date = r.timestamp[:10] if r.timestamp and len(r.timestamp) >= 10 else ""
            label = f"📁 Сессия: {current_session}"
            if ses_date:
                label += f"  |  {ses_date}"
            lines.append(label)
            lines.append("")

        ts = f" [{r.timestamp}]" if r.timestamp else ""
        role = f" ({r.source})" if r.source != "?" else ""
        if r.source == "chunk":
            if chunk_example is None:
                chunk_example = r.source_id
        elif memory_example is None:
            memory_example = r.source_id
        lines.append(f"{_reference(r)}{role}{ts}")
        text = (r.content or "")[:400]
        for line in text.split("\n")[:6]:
            lines.append(f"  {line}")
        lines.append("")

    if chunk_example is not None:
        lines.extend((
            "Чтобы прочитать очищенный диалог вокруг совпадения:",
            f"  memory_recall_context(chunk_id={chunk_example}, before=2, after=5)",
            "Чтобы увидеть исходные реплики дословно, добавь view=\"raw\".",
            "Число из chunk_id передавай только как chunk_id.",
        ))
    if memory_example is not None and chunk_example is None:
        lines.append(
            f"Для исходного диалога используй memory_recall_context(source_id={memory_example}, before=5, after=5), "
            "где source_id — значение memory_id."
        )
    return "\n".join(lines)


def _merge_chunk_text(results: list[SearchResult]) -> str:
    """Склеивает только подтверждённые текстом стыки окон."""
    sections: list[str] = []
    previous = None
    for result in results:
        text = (result.content or "").strip()
        if not text:
            continue
        if (
            previous is not None and previous.session_key == result.session_key
            and previous.memory_id_to is not None and result.memory_id_from is not None
            and result.memory_id_from <= previous.memory_id_to
        ):
            left = sections[-1]
            # Если окно началось внутри реплики, чанкер заново добавляет префикс роли.
            candidates = [text]
            for prefix in _CHUNK_PREFIXES:
                if text.startswith(prefix):
                    candidates.append(text[len(prefix):])
                    break
            best_overlap = 0
            tail = text
            for candidate in candidates:
                anchor = candidate[:_MIN_CHUNK_OVERLAP]
                if len(anchor) < _MIN_CHUNK_OVERLAP:
                    continue
                start = left.find(anchor, max(0, len(left) - len(candidate)))
                while start != -1:
                    overlap = len(left) - start
                    if candidate.startswith(left[start:]):
                        if overlap > best_overlap:
                            best_overlap = overlap
                            tail = candidate[overlap:]
                        break
                    start = left.find(anchor, start + 1)
            if best_overlap:
                sections[-1] += tail
            else:
                sections.append(text)
        else:
            sections.append(text)
        previous = result
    return "\n\n---\n\n".join(sections)


def _fmt_context(results: list[SearchResult], identifier: int, *, chunk: bool, view: str | None) -> str:
    id_name = "chunk_id" if chunk else "memory_id"
    reference = f"{id_name}={identifier}"
    if not results:
        return f"Запись [{reference}] не найдена."

    if chunk and view == "chunks" and results[0].source == "chunk" and results[0].content:
        refs = [
            _reference(result) + (" ← НАЙДЕН" if result.source_id == identifier else "")
            for result in results
        ]
        text = _merge_chunk_text(results)
        limit = 600 * len(results)
        if len(text) > limit:
            text = text[:limit] + "\n\n… Контекст сокращён."
        return "\n".join([f"Очищенный контекст вокруг [{reference}]:", *refs, "", text])
    elif chunk and results[0].source == "chunk":
        title = f"Исходный контекст для [{reference}] недоступен."
        if results[0].content:
            title += " Сохранённый фрагмент:"
    elif chunk and view != "raw":
        title = f"Очищенный диалог вокруг [{reference}]:"
    else:
        title = f"Исходный диалог вокруг [{reference}]:"
    lines = [title]
    for r in results:
        marker = " ← НАЙДЕНА" if r.source_id == identifier and (r.source == "chunk") == chunk else ""
        ts = f" [{r.timestamp}]" if r.timestamp else ""
        role = f" ({r.source})" if r.source != "?" else ""
        lines.append(f"{_reference(r)}{role}{ts}{marker}")
        for line in (r.content or "")[:600].split("\n")[:10]:
            lines.append(f"  {line}")
        lines.append("")
    return "\n".join(lines)


class MemoryRecallTool(Tool):
    """Поиск по личной памяти nanobot (FTS5 + векторный)."""

    name = "memory_recall"
    description = (
        "Ищет информацию в личной памяти агента по прошлым разговорам. "
        "Используй для вопросов о событиях, фактах, договорённостях, "
        "которые обсуждались ранее. Для текстового результата передай memory_id как source_id "
        "в memory_recall_context. Для векторного результата передай chunk_id как chunk_id."
    )
    parameters = {
        "type": "object",
        "properties": {
            "query": {
                "type": "string",
                "minLength": 1,
                "description": "Что искать — фраза или ключевые слова",
            },
            "mode": {
                "type": "string",
                "enum": ["auto", "fts", "vector", "user", "assistant"],
                "default": "auto",
                "description": "Режим поиска: auto (векторный + FTS), fts (только текст), "
                               "vector (только векторный), user (только user), assistant",
            },
            "limit": {
                "type": "integer",
                "default": 5,
                "description": "Максимум результатов",
            },
            "expand": {
                "type": "boolean",
                "default": True,
                "description": "Показать контекст (1-2 записи до/после) вокруг каждого результата",
            },
        },
    }

    def __init__(self, db_path: str, api_key: str = ""):
        self._db_path = db_path
        self._api_key = api_key

    @classmethod
    def create(cls, ctx):
        db_path = os.environ.get("MEMORY_DB_PATH", "")
        if not db_path:
            workspace = getattr(ctx, 'workspace', None)
            if workspace:
                db_path = str(Path(workspace) / "sessions" / "sessions.sqlite3")
            else:
                db_path = "sessions.sqlite3"
        # Пробуем alamp_config.json, запасной — ENV
        api_key = ""
        try:
            from .config import load_services
            services = load_services(db_path)
            for svc in services:
                if svc.get("api_key"):
                    api_key = svc["api_key"]
                    break
        except Exception:
            api_key = os.environ.get("OPENROUTER_API_KEY", "")
        return cls(db_path, api_key)

    async def execute(
        self,
        query: str,
        mode: str = "auto",
        limit: int = 5,
        expand: bool = True,
    ) -> str:
        query = query.strip()
        if not query:
            return self.error("Укажите, что искать в памяти.")

        try:
            results, mode_used = await memory_recall(
                query=query,
                db_path=self._db_path,
                mode=mode,
                limit=limit,
                expand=expand,
                api_key=self._api_key,
            )
        except Exception as exc:
            results = await asyncio.to_thread(
                memory_recall_sync,
                query=query,
                db_path=self._db_path,
                mode=mode if mode in ("user", "assistant") else "fts",
                limit=limit,
                expand=expand,
            )
            mode_used = f"sync fallback ({mode} → fts)"

        return _fmt_results(results, query, mode_info=mode_used)


class MemoryRecallContextTool(Tool):
    """Разворачивает контекст вокруг найденной записи в памяти."""

    name = "memory_recall_context"
    description = (
        "Раскрывает исходную запись по source_id (memory_id) или векторный чанк по chunk_id. "
        "По умолчанию для чанка показывает очищенные исходные реплики, а для source_id — дословные."
    )
    parameters = {
        "type": "object",
        "properties": {
            "source_id": {
                "type": "integer",
                "description": "Число из [memory_id=...] для текстового результата.",
            },
            "chunk_id": {
                "type": "integer",
                "description": "Число из [chunk_id=...] для векторного результата.",
            },
            "view": {
                "type": "string",
                "enum": ["raw", "cleaned", "chunks"],
                "description": (
                    "raw — дословные сообщения, cleaned — очистка исходных реплик по chunk_id, "
                    "chunks — просмотр сохранённых окон. Обычно можно не указывать."
                ),
            },
            "before": {
                "type": "integer",
                "default": 5,
                "description": "Сколько записей показать до (по умолчанию 5)",
            },
            "after": {
                "type": "integer",
                "default": 5,
                "description": "Сколько записей показать после (по умолчанию 5)",
            },
        },
    }

    def __init__(self, db_path: str):
        self._db_path = db_path

    @classmethod
    def create(cls, ctx):
        db_path = os.environ.get("MEMORY_DB_PATH", "")
        if not db_path:
            workspace = getattr(ctx, 'workspace', None)
            if workspace:
                db_path = str(Path(workspace) / "sessions" / "sessions.sqlite3")
            else:
                db_path = "sessions.sqlite3"
        return cls(db_path)

    async def execute(
        self, source_id: int | None = None, before: int = 5, after: int = 5,
        chunk_id: int | None = None, view: str | None = None,
    ) -> str:
        try:
            results = await asyncio.to_thread(
                memory_recall_context,
                db_path=self._db_path,
                source_id=source_id,
                before=before,
                after=after,
                chunk_id=chunk_id,
                view=view,
            )
        except Exception as exc:
            return self.error(f"Ошибка получения контекста: {exc}")

        return _fmt_context(results, chunk_id if chunk_id is not None else source_id,
                            chunk=chunk_id is not None, view=view)
