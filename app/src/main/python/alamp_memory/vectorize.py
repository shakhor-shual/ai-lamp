"""Векторизация памяти: сборка чанков и запись эмбеддингов в sqlite-vec."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import sqlite3
import time
from collections import OrderedDict

from .chunk_text import get_selector, parse_message_extra, passes_filter, prepare_message_text
from .search import _load_vec, _vec_to_blob

logger = logging.getLogger(__name__)

# ─── Конфиг ─────────────────────────────────────────────────────────────
WINDOW_MIN = 200       # мин. токенов в чанке
WINDOW_MAX = 500       # макс. токенов в чанке
OVERLAP = 0.30         # доля перекрытия окон
MAX_WORD_EXTENSION = 32  # символов на край, чтобы длинные URL не раздували чанк
BATCH_SIZE = 8         # текстов на запрос эмбеддинга
MAX_ATTEMPTS = 3       # попыток на чанк
READ_CHUNK = 500       # записей memories за проход
WORKER_ID = "raw-v2"
RULES_VERSION = "v2-snake-30"
MODEL = "bge-m3-q4_k_m"

def detect_lang(text: str) -> str:
    """Определяет язык текста: ru / en / mixed."""
    if not text:
        return "ru"
    letters = [c for c in text if c.isalpha()]
    if not letters:
        return "ru"
    cyr = sum(1 for c in letters if "\u0400" <= c <= "\u04FF")
    lat = len(letters) - cyr
    if cyr and lat:
        return "mixed" if min(cyr, lat) / len(letters) > 0.15 else ("ru" if cyr > lat else "en")
    return "ru" if cyr else "en"


def count_tokens(text: str) -> int:
    """Приблизительный подсчёт токенов."""
    if not text:
        return 0
    letters = [c for c in text if c.isalpha()]
    if not letters:
        return max(1, len(text) // 4)
    cyr = sum(1 for c in letters if "\u0400" <= c <= "\u04FF")
    div = 5 if cyr / len(letters) > 0.5 else 4
    return max(1, len(text) // div)


# ─── Загрузка сообщений ────────────────────────────────────────────────
def load_messages(conn: sqlite3.Connection, after_id: int, limit: int | None = None,
                  max_id: int | None = None) -> list[dict]:
    """Загружает сообщения из memories после after_id."""
    if max_id is not None:
        cur = conn.execute(
            "SELECT id, session_key, role, content, timestamp, extra "
            "FROM memories "
            "WHERE id > ? AND id <= ? AND content IS NOT NULL "
            "ORDER BY id LIMIT ?",
            (after_id, max_id, limit or READ_CHUNK),
        )
    else:
        cur = conn.execute(
            "SELECT id, session_key, role, content, timestamp, extra "
            "FROM memories "
            "WHERE id > ? AND content IS NOT NULL "
            "ORDER BY id LIMIT ?",
            (after_id, limit or READ_CHUNK),
        )
    rows = []
    for row in cur.fetchall():
        rows.append({
            "id": row[0],
            "session_key": row[1],
            "role": row[2],
            "content": row[3],
            "timestamp": row[4],
            "extra": parse_message_extra(row[5]),
        })
    return rows


# ─── Сборка чанков ─────────────────────────────────────────────────────
def make_chunk(parts: list, *, store_raw: bool = True) -> dict | None:
    """Собирает один чанк из списка (msg, text)."""
    enriched = []
    for msg, t in parts:
        if not t:
            continue
        selector = get_selector(msg)
        enriched.append(f"{selector}{t}")
    content = "\n\n".join(enriched)
    if not content:
        return None
    msgs = [m for m, _ in parts]
    from_id = min(m["id"] for m in msgs)
    to_id = max(m["id"] for m in msgs)
    roles = list(OrderedDict.fromkeys(m["role"] for m in msgs))
    question = None
    for m, t in parts:
        if m["role"] == "user" and t:
            question = t[:500]
            break
    return {
        "session_key": msgs[0]["session_key"],
        "message_id_from": from_id,
        "message_id_to": to_id,
        "chunk_no": 0,
        "roles": json.dumps(roles, ensure_ascii=False),
        "ts_from": min(m["timestamp"] for m in msgs),
        "ts_to": max(m["timestamp"] for m in msgs),
        "kind": "thought",
        "question": question,
        "lang": detect_lang(content),
        "content": content,
        "content_raw": "\n\n".join(m["content"] for m in msgs) if store_raw else None,
        "model": MODEL,
        "rules_version": RULES_VERSION,
    }


def _extend_to_word_boundary(text: str, offset: int, direction: int) -> int:
    """Сдвигает срез наружу до ближайшего пробела или края текста."""
    boundary = offset
    for _ in range(MAX_WORD_EXTENSION + 1):
        if (
            boundary == 0 or boundary == len(text)
            or text[boundary - 1].isspace() or text[boundary].isspace()
        ):
            return boundary
        boundary += direction
    return offset


def build_chunks(stream: list[dict], *, store_raw: bool = True) -> list[dict]:
    """Собирает чанки из потока сообщений (скользящее окно)."""
    segs = []
    pos = 0
    for msg in stream:
        t = prepare_message_text(msg)
        if not t:
            continue
        n = count_tokens(t)
        segs.append((msg, t, pos, pos + n))
        pos += n

    if not segs:
        return []
    total = pos

    if total < WINDOW_MIN:
        return [make_chunk([(m, t) for m, t, _, _ in segs], store_raw=store_raw)]

    chunks = []
    start = 0
    while start < total:
        end = min(start + WINDOW_MAX, total)
        parts = []
        for msg, t, s, e in segs:
            if e <= start or s >= end:
                continue
            t_start = max(0, int((start - s) * len(t) // max(1, e - s))) if s < start else 0
            t_end = min(len(t), int((end - s) * len(t) // max(1, e - s))) if e > end else len(t)
            t_start = _extend_to_word_boundary(t, t_start, -1)
            t_end = _extend_to_word_boundary(t, t_end, 1)
            sub = t[t_start:t_end].strip()
            if sub:
                parts.append((msg, sub))
        ch = make_chunk(parts, store_raw=store_raw)
        if ch:
            chunks.append(ch)
        if end >= total:
            break
        start = end - int(WINDOW_MAX * OVERLAP)

    # Нумеруем чанки внутри одной группы
    by_key: dict[tuple, list] = {}
    for ch in chunks:
        key = (ch["session_key"], ch["message_id_from"], ch["message_id_to"])
        by_key.setdefault(key, []).append(ch)
    for lst in by_key.values():
        for i, ch in enumerate(lst):
            ch["chunk_no"] = i
    return chunks


# ─── Эмбеддинг ─────────────────────────────────────────────────────────
def _index_services(db_path: str) -> list[dict]:
    from .config import load_services

    services = load_services(db_path)
    if not services and (url := os.environ.get("LOCAL_EMBED_URL")):
        services = [{"url": url, "model": MODEL}]
    candidates = []
    for service in services:
        if not service.get("indexing", True):
            continue
        model = service.get("model") or "bge-m3"
        if model.casefold() in (MODEL, "bge-m3", "baai/bge-m3"):
            candidates.append({**service, "model": model})
    return candidates


async def _embed_batch(texts: list[str], db_path: str, api_key: str = "") -> list[list[float]]:
    """Получает векторы той же модели, которой построен индекс v2."""
    from .embed import request_embedding_batch

    candidates = _index_services(db_path)
    if not candidates:
        raise RuntimeError(f"Для векторизации нужен сервис индексации с моделью {MODEL}")

    for attempt in range(MAX_ATTEMPTS):
        for service in candidates:
            try:
                return await request_embedding_batch(service, texts, api_key)
            except Exception as exc:
                logger.warning("Ошибка эмбеддинга (%s), попытка %d", type(exc).__name__, attempt + 1)
        if attempt + 1 < MAX_ATTEMPTS:
            await asyncio.sleep(2 ** (attempt + 1))
    raise RuntimeError("Сервис индексации не вернул полный батч эмбеддингов")


# ─── Работа с worker_state ─────────────────────────────────────────────
def get_state(conn: sqlite3.Connection) -> tuple[int, str]:
    """Читает состояние воркера."""
    cur = conn.cursor()
    cur.row_factory = None
    cur.execute(
        "SELECT last_processed_id, rules_version FROM worker_state WHERE worker_id=?",
        (WORKER_ID,),
    )
    row = cur.fetchone()
    if row:
        return row[0], row[1]
    return 0, RULES_VERSION


def set_state(conn: sqlite3.Connection, last_id: int, stats: dict) -> None:
    """Обновляет состояние воркера."""
    conn.execute(
        """INSERT INTO worker_state (worker_id, last_processed_id, last_run_at, stats, rules_version)
           VALUES (?, ?, datetime('now'), ?, ?)
           ON CONFLICT(worker_id) DO UPDATE SET last_processed_id=excluded.last_processed_id,
               last_run_at=excluded.last_run_at, stats=excluded.stats,
               rules_version=excluded.rules_version, last_error=NULL""",
        (WORKER_ID, last_id, json.dumps(stats, ensure_ascii=False), RULES_VERSION),
    )


# ─── Запись в БД ───────────────────────────────────────────────────────
def _write_chunk(conn: sqlite3.Connection, ch: dict, seq: int, text_columns: tuple[str, ...]) -> int:
    """Сохраняет указатель на реплики, а в старой схеме также текст чанка."""
    fields = ("session_key", "message_id_from", "message_id_to", "chunk_no", "rules_version",
              "chunk_seq", "roles", "ts_from", "ts_to", "kind", "question", "lang", "model",
              *text_columns)
    values = tuple(seq if field == "chunk_seq" else ch[field] for field in fields)
    updates = ", ".join(f"{field}=excluded.{field}" for field in fields[6:])
    cur = conn.execute(
        f"""INSERT INTO chunks ({", ".join(fields)})
           VALUES ({", ".join("?" for _ in fields)})
           ON CONFLICT(session_key, message_id_from, message_id_to, chunk_no, rules_version)
           DO UPDATE SET {updates}, updated_at=datetime('now')
           RETURNING id""",
        values,
    )
    return cur.fetchone()[0]


def _write_vec(conn: sqlite3.Connection, rowid: int, embedding: list[float]) -> None:
    """Пишет эмбеддинг в vec_chunks."""
    conn.execute("DELETE FROM vec_chunks WHERE rowid = ?", (rowid,))
    conn.execute(
        "INSERT INTO vec_chunks(rowid, embedding) VALUES (?, ?)",
        (rowid, _vec_to_blob(embedding)),
    )


# ─── Один проход ───────────────────────────────────────────────────────
def _indexable_messages(rows: list[dict]) -> dict[str, list[dict]]:
    sessions = {}
    for message in rows:
        sessions.setdefault(message["session_key"], []).append(message)

    kept = {}
    for key, messages in sessions.items():
        for i, message in enumerate(messages):
            content = message.get("content") or ""
            next_is_assistant = i + 1 < len(messages) and messages[i + 1]["role"] == "assistant"
            if passes_filter(
                message["role"], content, message.get("extra") or {},
                len(content) < 30, next_is_assistant,
            ):
                kept.setdefault(key, []).append(message)
    return kept


def _background_boundary(conn: sqlite3.Connection, position: int) -> int | None:
    candidates = conn.execute(
        """SELECT id, julianday(timestamp) > julianday('now', '-60 seconds'),
                  julianday(timestamp) <= julianday('now', '-30 minutes')
           FROM memories WHERE id > ? AND content IS NOT NULL ORDER BY id LIMIT ?""",
        (position, READ_CHUNK),
    ).fetchall()

    aged = {}
    for message_id, recent, idle in candidates:
        if recent:
            break
        aged[message_id] = bool(idle)
    if not aged:
        return None

    max_id = next(reversed(aged))
    if len(aged) == READ_CHUNK:
        return max_id

    # A cursor is shared across sessions, so defer the batch if a session
    # still has a short active tail. Idle tails can be flushed eventually.
    for messages in _indexable_messages(load_messages(conn, position, max_id=max_id)).values():
        tokens = sum(count_tokens(prepare_message_text(message) or "") for message in messages)
        if tokens < WINDOW_MIN and not aged[messages[-1]["id"]]:
            return None
    return max_id


async def vectorize_once(
    conn: sqlite3.Connection,
    after_id: int,
    db_path: str = "",
    api_key: str = "",
    limit: int | None = None,
    max_id: int | None = None,
) -> tuple[int, dict]:
    """Один проход векторизации: читает memories → собирает чанки → пишет эмбеддинги.

    Returns:
        (new_last_id, stats)
    """
    stats = {"read": 0, "filtered": 0, "chunks": 0, "embedded": 0, "errors": 0}

    if max_id is not None and after_id >= max_id:
        return after_id, stats

    rows = load_messages(conn, after_id, limit, max_id)
    if not rows:
        return after_id, stats
    stats["read"] = len(rows)

    kept_by_session = _indexable_messages(rows)
    stats["filtered"] = stats["read"] - sum(map(len, kept_by_session.values()))

    columns = {row[1] for row in conn.execute("PRAGMA table_info(chunks)")}
    text_columns = tuple(name for name in ("content", "content_raw") if name in columns)
    all_chunks = []
    for sk, msgs in kept_by_session.items():
        all_chunks.extend(build_chunks(msgs, store_raw="content_raw" in columns))
    all_chunks = [c for c in all_chunks if c]
    stats["chunks"] = len(all_chunks)
    if all_chunks and not _load_vec(conn):
        raise RuntimeError("sqlite-vec недоступен")

    embeddings = []
    for i in range(0, len(all_chunks), BATCH_SIZE):
        batch = all_chunks[i:i + BATCH_SIZE]
        embeddings.extend(await _embed_batch([ch["content"] for ch in batch], db_path, api_key))

    new_after = rows[-1]["id"]
    own_transaction = not conn.in_transaction
    if own_transaction:
        conn.execute("BEGIN IMMEDIATE")
    try:
        current, _ = get_state(conn)
        if current != after_id:
            raise RuntimeError("Позиция воркера изменилась во время индексации")
        seq_by_session = {}
        for session_key in kept_by_session:
            seq_by_session[session_key] = conn.execute(
                "SELECT COALESCE(MAX(chunk_seq), 0) FROM chunks WHERE session_key=?",
                (session_key,),
            ).fetchone()[0]
        for ch, vec in zip(all_chunks, embeddings, strict=True):
            session_key = ch["session_key"]
            seq_by_session[session_key] += 1
            rowid = _write_chunk(conn, ch, seq_by_session[session_key], text_columns)
            _write_vec(conn, rowid, vec)
        stats["embedded"] = len(embeddings)
        set_state(conn, new_after, stats)
        if own_transaction:
            conn.commit()
    except BaseException:
        if own_transaction:
            conn.rollback()
        raise
    return new_after, stats


# ─── Полная перестройка ────────────────────────────────────────────────
async def vectorize_rebuild(
    conn: sqlite3.Connection,
    db_path: str = "",
    api_key: str = "",
) -> dict:
    """Полная перестройка: очистка и перевекторизация с нуля."""
    logger.info("REBUILD: очистка chunks/vec_chunks/embedding_errors")

    if not _load_vec(conn):
        raise RuntimeError("sqlite-vec недоступен")
    total = {"read": 0, "filtered": 0, "chunks": 0, "embedded": 0, "errors": 0}
    t0 = time.time()

    conn.execute("BEGIN IMMEDIATE")
    with conn:
        conn.execute("DELETE FROM vec_chunks")
        conn.execute("DELETE FROM chunks")
        conn.execute("DELETE FROM embedding_errors")
        set_state(conn, 0, total)
        pos = 0
        while True:
            pos, stats = await vectorize_once(conn, pos, db_path, api_key)
            if stats["read"] == 0:
                break
            for key in total:
                total[key] += stats[key]
            logger.info("  проход: %s", stats)

    logger.info("REBUILD завершён за %.0fs: %s", time.time() - t0, total)
    return total


# ─── Статус векторизации ───────────────────────────────────────────────
def vectorize_status(db_path: str) -> str:
    """Показывает статистику векторизации."""
    if not os.path.exists(db_path):
        return f"❌ База не найдена: {db_path}"

    conn = sqlite3.connect(db_path)
    conn.row_factory = sqlite3.Row

    try:
        # worker_state
        cur = conn.execute("SELECT * FROM worker_state WHERE worker_id=?", (WORKER_ID,))
        ws = cur.fetchone()

        # memories
        cur = conn.execute("SELECT MAX(id) FROM memories")
        max_mem = cur.fetchone()[0] or 0
        cur = conn.execute("SELECT MIN(id) FROM memories")
        min_mem = cur.fetchone()[0] or 0
        cur = conn.execute("SELECT COUNT(*) FROM memories")
        total_mem = cur.fetchone()[0]

        # chunks
        cur = conn.execute("SELECT COUNT(*) FROM chunks")
        total_chunks = cur.fetchone()[0]
        cur = conn.execute("SELECT MIN(message_id_from), MAX(message_id_to) FROM chunks")
        r = cur.fetchone()
        chunks_from = r[0] or 0
        chunks_to = r[1] or 0

        # vec_chunks
        _load_vec(conn)
        try:
            cur = conn.execute("SELECT COUNT(*) FROM vec_chunks")
            total_vec = cur.fetchone()[0]
        except Exception:
            total_vec = -1

        # Необработанные
        last_id = ws["last_processed_id"] if ws else 0
        cur = conn.execute("SELECT COUNT(*) FROM memories WHERE id > ?", (last_id,))
        pending = cur.fetchone()[0]

        lines = [
            "📊 **Статус векторизации:**\n",
            f"  **worker_state:** last_processed_id = {last_id}",
            f"  **memories:** всего {total_mem}, id {min_mem} .. {max_mem}",
            f"  **chunks:** всего {total_chunks}, покрывают id {chunks_from} .. {chunks_to}",
            f"  **vec_chunks:** {total_vec if total_vec >= 0 else 'недоступно (sqlite-vec)'}",
            f"  **необработано:** {pending} записей после last_processed_id",
        ]

        if pending == 0 and last_id >= max_mem:
            lines.append("\n  ✅ **Всё векторизовано.** Новых записей нет.")
        elif pending == 0 and last_id < max_mem:
            lines.append(f"\n  ⚠️ **Несоответствие:** last_processed_id ({last_id}) < MAX(id) ({max_mem}), "
                         f"но pending = 0. Возможно, записи отфильтрованы.")
        else:
            lines.append(f"\n  🔄 **Требуется инкрементальная векторизация:** {pending} записей.")

        return "\n".join(lines)
    finally:
        conn.close()


# ─── Основная функция для вызова из инструмента ────────────────────────
async def run_vectorize(
    db_path: str,
    mode: str = "incremental",
    api_key: str = "",
) -> str:
    """Запускает векторизацию SQLite базы.

    Args:
        db_path: Путь к SQLite БД.
        mode: "incremental" — добрать новые, "rebuild" — перестроить всё,
              "status" — показать статистику.
        api_key: Ключ OpenRouter для эмбеддинга (если нет в конфиге).

    Returns:
        Строка с результатом.
    """
    if not os.path.exists(db_path):
        return f"❌ База не найдена: {db_path}"

    if mode == "status":
        return vectorize_status(db_path)

    conn = sqlite3.connect(db_path)
    conn.execute("PRAGMA journal_mode=WAL")

    try:
        if mode == "rebuild":
            total = await vectorize_rebuild(conn, db_path, api_key)
            return (
                f"✅ Перестройка завершена:\n"
                f"  прочитано: {total['read']}\n"
                f"  отфильтровано: {total['filtered']}\n"
                f"  собрано чанков: {total['chunks']}\n"
                f"  векторизовано: {total['embedded']}\n"
                f"  ошибок: {total['errors']}"
            )
        else:  # incremental
            pos, _ = get_state(conn)
            if pos == 0 and conn.execute("SELECT 1 FROM chunks LIMIT 1").fetchone():
                raise RuntimeError("В базе уже есть чанки, но нет сохранённой позиции воркера")
            cur = conn.execute("SELECT MAX(id) FROM memories")
            max_id = cur.fetchone()[0]
            if max_id is None or pos >= max_id:
                return "✅ Всё уже векторизовано (новых записей нет)"

            pos, stats = await vectorize_once(conn, pos, db_path, api_key, max_id=max_id)
            return (
                f"✅ Инкрементальная векторизация:\n"
                f"  прочитано: {stats['read']}\n"
                f"  отфильтровано: {stats['filtered']}\n"
                f"  собрано чанков: {stats['chunks']}\n"
                f"  векторизовано: {stats['embedded']}\n"
                f"  ошибок: {stats['errors']}"
            )
    finally:
        conn.close()


async def index_in_background(db_path: str) -> None:
    """Catch up in small batches while the gateway owns this database."""
    last_error = None
    while True:
        delay = 30
        try:
            if _index_services(db_path):
                conn = sqlite3.connect(db_path, timeout=0.25)
                try:
                    position, _ = get_state(conn)
                    if position == 0 and conn.execute("SELECT 1 FROM chunks LIMIT 1").fetchone():
                        raise RuntimeError("В базе уже есть чанки, но нет сохранённой позиции воркера")
                    max_id = _background_boundary(conn, position)
                    if max_id is not None:
                        _, stats = await vectorize_once(conn, position, db_path, max_id=max_id)
                        if stats["read"] == READ_CHUNK:
                            delay = 2
                finally:
                    conn.close()
            last_error = None
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            error = type(exc).__name__, str(exc)
            if error != last_error:
                logger.warning("Background memory indexing: %s", exc)
                last_error = error
            delay = 60
        await asyncio.sleep(delay)
