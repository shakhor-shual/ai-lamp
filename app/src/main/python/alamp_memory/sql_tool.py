"""Read-only SQL over the active NanoBot memory database."""

from __future__ import annotations

import asyncio
import json
import math
import os
import sqlite3
import time
from contextlib import closing
from pathlib import Path

from nanobot.agent.tools.base import Tool

from .search import _load_vec

_MAX_SQL = 16_000
_MAX_ROWS = 100
_MAX_VALUE = 2_000
_MAX_OUTPUT = 16_000
_QUERY_SECONDS = 2
_SCHEMA_PRAGMAS = {
    "table_info", "table_xinfo", "table_list", "index_list", "index_info",
    "index_xinfo", "foreign_key_list",
}
_READ_ACTIONS = {sqlite3.SQLITE_SELECT, sqlite3.SQLITE_READ, sqlite3.SQLITE_RECURSIVE}
_DISALLOWED_FUNCTIONS = {"load_extension", "readfile", "writefile", "fts3_tokenizer"}


def _authorize(action, name, argument, database, _source):
    if database not in (None, "main"):
        return sqlite3.SQLITE_DENY
    if action in _READ_ACTIONS:
        return sqlite3.SQLITE_OK
    if action == sqlite3.SQLITE_FUNCTION and (argument or name or "").lower() not in _DISALLOWED_FUNCTIONS:
        return sqlite3.SQLITE_OK
    if action == sqlite3.SQLITE_PRAGMA:
        pragma = (name or "").lower()
        if pragma in _SCHEMA_PRAGMAS or (pragma == "data_version" and argument is None):
            return sqlite3.SQLITE_OK
    return sqlite3.SQLITE_DENY


def _json_cell(value):
    if isinstance(value, bytes):
        return {"blob_bytes": len(value)}, True
    if isinstance(value, str) and len(value) > _MAX_VALUE:
        return value[:_MAX_VALUE] + "…", True
    if isinstance(value, float) and not math.isfinite(value):
        return str(value), False
    return value, False


def _read_sql(database: str, query: str, limit: int) -> str:
    if not query.strip() or len(query) > _MAX_SQL:
        raise ValueError(f"Укажите один SQL-запрос длиной до {_MAX_SQL} символов.")
    if not database:
        raise ValueError("Шлюз ещё не определил базу памяти агента.")
    uri = Path(database).resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True, timeout=_QUERY_SECONDS)) as conn:
        conn.execute("PRAGMA query_only = ON")
        conn.execute("PRAGMA trusted_schema = OFF")
        if conn.execute(
            "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='vec_chunks'"
        ).fetchone() and _load_vec(conn):
            # Подключаем vec0 до запрета служебных операций виртуальных таблиц.
            conn.execute("SELECT 1 FROM vec_chunks LIMIT 0")
        conn.set_authorizer(_authorize)
        if hasattr(conn, "setlimit"):
            conn.setlimit(sqlite3.SQLITE_LIMIT_LENGTH, 16 * 1024 * 1024)
        deadline = time.monotonic() + _QUERY_SECONDS
        conn.set_progress_handler(lambda: int(time.monotonic() >= deadline), 1_000)
        cursor = conn.execute(query)
        if cursor.description is None:
            raise ValueError("Запрос должен возвращать строки.")
        columns = [field[0] for field in cursor.description]
        header = json.dumps(columns, ensure_ascii=False)
        if len(header) > _MAX_OUTPUT // 2:
            raise ValueError("Слишком длинные имена колонок. Укажите короткие псевдонимы.")
        rows = []
        size = len(header)
        truncated_values = False
        truncated_rows = False
        for row in cursor:
            cells = [_json_cell(value) for value in row]
            encoded = json.dumps([value for value, _ in cells], ensure_ascii=False)
            if len(rows) >= limit or size + len(encoded) + 1 > _MAX_OUTPUT:
                truncated_rows = True
                break
            rows.append(encoded)
            size += len(encoded) + 1
            truncated_values |= any(truncated for _, truncated in cells)
    lines = [f"Колонки: {header}", f"Строки ({len(rows)}):", *rows]
    if truncated_rows:
        lines.append("Выдача ограничена. Уточните фильтр или используйте ORDER BY и LIMIT/OFFSET.")
    if truncated_values:
        lines.append("Длинные значения сокращены. Для BLOB показан размер в байтах.")
    return "\n".join(lines)


class MemorySqlTool(Tool):
    name = "memory_sql"
    description = (
        "Выполняет один читающий SQL-запрос к текущей базе памяти. "
        "Используй SELECT из sqlite_schema и PRAGMA table_info для знакомства со схемой, "
        "а SELECT, WITH и JOIN — для точных выборок, дат и подсчётов. "
        "Запись и подключение других файлов запрещены."
    )
    parameters = {
        "type": "object",
        "properties": {
            "query": {"type": "string", "minLength": 1, "maxLength": _MAX_SQL},
            "limit": {"type": "integer", "minimum": 1, "maximum": _MAX_ROWS, "default": 30},
        },
        "required": ["query"],
    }

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self, query: str, limit: int = 30) -> str:
        try:
            return await asyncio.to_thread(
                _read_sql, os.environ.get("MEMORY_DB_PATH", ""), query, max(1, min(limit, _MAX_ROWS))
            )
        except (sqlite3.Error, ValueError, OSError) as exc:
            return self.error(f"SQL-запрос не выполнен: {exc}")
