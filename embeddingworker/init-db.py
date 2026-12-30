#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
init-db.py — ПОЛНАЯ инициализация SQLite для nanobot 0.4.

Что делает:
  1. Проверяет/создаёт структуру nanobot 0.4 (sessions, messages, memories...)
  2. Создаёт FTS5 + триггеры для полнотекстового поиска
  3. Загружает sqlite-vec расширение для векторного поиска
  4. Создаёт vec0 таблицу для эмбеддингов
  5. Импортирует memories из PostgreSQL
  6. Импортирует chunks с эмбеддингами из PostgreSQL (с конвертацией в sqlite-vec)

Запуск:
  python3 init-db.py                                          # только структура
  python3 init-db.py --import-pg                              # структура + импорт
  python3 init-db.py --import-pg --rebuild                    # очистить + импорт
  python3 init-db.py --import-pg --pg-schema memory_lissa     # другая схема
  python3 init-db.py --import-pg --owner ubuntu               # chown после создания

Env:
  SQLITE_PATH   — путь к SQLite БД (или --sqlite-path)
  PG*           — параметры PostgreSQL (PGDATABASE, PGUSER, PGPASSWORD, PGHOST, PGPORT)
  PGSCHEMA      — схема в PostgreSQL (по умолч. memory_lana, или --pg-schema)
"""

from __future__ import annotations

import argparse
import json
import os
import sqlite3
import struct
import sys
import time

# ─── Путь к БД (заполняется в main после разбора аргументов) ──────────
SQLITE_PATH = ""

def resolve_sqlite_path(cli_path: str = "") -> str:
    """Определяет путь к SQLite БД: аргумент CLI → env → кандидаты."""
    if cli_path:
        return cli_path
    env_path = os.environ.get("SQLITE_PATH", "")
    if env_path:
        return env_path
    candidates = [
        "/home/ubuntu/experiments/nanobot/nanobot-home/sessions/7ed8d376a7bedc813d8c2d339d5780fc/sessions.sqlite3",
        "/workspace/sessions/sessions.sqlite3",
        "./sessions/sessions.sqlite3",
    ]
    for p in candidates:
        if os.path.exists(p):
            return p
    return ""

# ─── Эталонная структура nanobot 0.4 ──────────────────────────────────
NANOBOT_TABLES = {
    "sessions": """
        CREATE TABLE IF NOT EXISTS sessions (
            key TEXT PRIMARY KEY, created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
            metadata TEXT NOT NULL, provider_state TEXT, last_archived INTEGER NOT NULL,
            revision INTEGER NOT NULL, generation TEXT NOT NULL,
            title TEXT NOT NULL, preview TEXT NOT NULL, visible_updated_at TEXT
        )
    """,
    "messages": """
        CREATE TABLE IF NOT EXISTS messages (
            session_key TEXT NOT NULL REFERENCES sessions(key) ON DELETE CASCADE,
            position INTEGER NOT NULL, record TEXT NOT NULL,
            PRIMARY KEY (session_key, position)
        )
    """,
    "memories": """
        CREATE TABLE IF NOT EXISTS memories (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            session_key TEXT NOT NULL,
            seq INTEGER NOT NULL,
            role TEXT NOT NULL,
            content TEXT,
            timestamp TEXT,
            tool_calls TEXT,
            extra TEXT DEFAULT '{}'
        )
    """,
    "checkpoints": """
        CREATE TABLE IF NOT EXISTS checkpoints (
            session_key TEXT PRIMARY KEY REFERENCES sessions(key) ON DELETE CASCADE,
            record TEXT NOT NULL
        )
    """,
    "pending_inputs": """
        CREATE TABLE IF NOT EXISTS pending_inputs (
            session_key TEXT NOT NULL REFERENCES sessions(key) ON DELETE CASCADE,
            kind TEXT NOT NULL, position INTEGER NOT NULL, record TEXT NOT NULL,
            PRIMARY KEY (session_key, kind, position)
        )
    """,
    "history_heads": """
        CREATE TABLE IF NOT EXISTS history_heads (
            session_key TEXT PRIMARY KEY REFERENCES sessions(key) ON DELETE CASCADE,
            revision INTEGER NOT NULL DEFAULT 0,
            updated_at_ms INTEGER NOT NULL DEFAULT 0,
            preview TEXT NOT NULL DEFAULT '', user_preview TEXT NOT NULL DEFAULT ''
        )
    """,
    "history_turns": """
        CREATE TABLE IF NOT EXISTS history_turns (
            session_key TEXT NOT NULL REFERENCES sessions(key) ON DELETE CASCADE,
            ordinal INTEGER NOT NULL, record_count INTEGER NOT NULL,
            byte_count INTEGER NOT NULL, user_count INTEGER NOT NULL,
            completed INTEGER NOT NULL,
            PRIMARY KEY (session_key, ordinal)
        )
    """,
    "history_entries": """
        CREATE TABLE IF NOT EXISTS history_entries (
            session_key TEXT NOT NULL, turn_ordinal INTEGER NOT NULL,
            position INTEGER NOT NULL, kind TEXT NOT NULL, record TEXT NOT NULL,
            PRIMARY KEY (session_key, turn_ordinal, position),
            FOREIGN KEY (session_key, turn_ordinal)
                REFERENCES history_turns(session_key, ordinal) ON DELETE CASCADE
        )
    """,
    "session_archives": """
        CREATE TABLE IF NOT EXISTS session_archives (
            key TEXT PRIMARY KEY REFERENCES sessions(key)
                ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED,
            archived_at TEXT NOT NULL
        )
    """,
    "storage_meta": """
        CREATE TABLE IF NOT EXISTS storage_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)
    """,
}

NANOBOT_INDEXES = {
    "sessions_updated": """
        CREATE INDEX IF NOT EXISTS sessions_updated ON sessions(updated_at DESC)
    """,
    "history_input_identity": """
        CREATE UNIQUE INDEX IF NOT EXISTS history_input_identity ON history_entries (
            session_key, json_extract(record, '$.content.input_id')
        ) WHERE kind='input'
    """,
}

# ─── Дополнительная структура ─────────────────────────────────────────

CHUNKS_TABLE = """
    CREATE TABLE IF NOT EXISTS chunks (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        session_key TEXT,
        message_id_from INTEGER,
        message_id_to INTEGER,
        chunk_no INTEGER DEFAULT 0,
        roles TEXT,
        ts_from TEXT,
        ts_to TEXT,
        kind TEXT,
        chunk_seq INTEGER,
        question TEXT,
        lang TEXT,
        content TEXT,
        content_raw TEXT,
        embedding BLOB,
        model TEXT,
        rules_version TEXT,
        created_at TEXT DEFAULT (datetime('now')),
        updated_at TEXT DEFAULT (datetime('now')),
        UNIQUE(session_key, message_id_from, message_id_to, chunk_no, rules_version)
    )
"""

FTS5_TABLE = """
    CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(
        content,
        tokenize='unicode61',
        content=memories,
        content_rowid=id
    )
"""

FTS5_TRIGGER_INSERT = """
    CREATE TRIGGER IF NOT EXISTS memories_ai AFTER INSERT ON memories BEGIN
        INSERT INTO memories_fts(rowid, content) VALUES (new.id, new.content);
    END
"""
FTS5_TRIGGER_DELETE = """
    CREATE TRIGGER IF NOT EXISTS memories_ad AFTER DELETE ON memories BEGIN
        INSERT INTO memories_fts(memories_fts, rowid, content) VALUES('delete', old.id, old.content);
    END
"""
FTS5_TRIGGER_UPDATE = """
    CREATE TRIGGER IF NOT EXISTS memories_au AFTER UPDATE ON memories BEGIN
        INSERT INTO memories_fts(memories_fts, rowid, content) VALUES('delete', old.id, old.content);
        INSERT INTO memories_fts(rowid, content) VALUES (new.id, new.content);
    END
"""

WORKER_STATE_TABLE = """
    CREATE TABLE IF NOT EXISTS worker_state (
        worker_id TEXT PRIMARY KEY,
        last_processed_id INTEGER NOT NULL DEFAULT 0,
        rules_version TEXT NOT NULL DEFAULT 'v2-snake',
        last_run_at TEXT,
        stats TEXT,
        last_error TEXT
    )
"""

EMBEDDING_ERRORS_TABLE = """
    CREATE TABLE IF NOT EXISTS embedding_errors (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        message_id_from INTEGER NOT NULL,
        message_id_to INTEGER NOT NULL,
        content_hash TEXT NOT NULL,
        error_sample TEXT,
        error TEXT,
        attempts INTEGER NOT NULL DEFAULT 1,
        created_at TEXT DEFAULT (datetime('now')),
        UNIQUE(content_hash)
    )
"""

EXTRA_INDEXES = [
    "CREATE INDEX IF NOT EXISTS idx_memories_session ON memories(session_key)",
    "CREATE INDEX IF NOT EXISTS idx_memories_seq ON memories(seq)",
    "CREATE INDEX IF NOT EXISTS idx_memories_role ON memories(role)",
    "CREATE INDEX IF NOT EXISTS idx_chunks_session ON chunks(session_key)",
    "CREATE INDEX IF NOT EXISTS idx_chunks_message_id ON chunks(message_id_from, message_id_to)",
]


# ─── Утилиты ───────────────────────────────────────────────────────────
def log(msg):
    print(f"  {msg}", flush=True)


def table_exists(conn, name: str) -> bool:
    cur = conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name=?", (name,))
    return cur.fetchone() is not None


def trigger_exists(conn, name: str) -> bool:
    cur = conn.execute("SELECT name FROM sqlite_master WHERE type='trigger' AND name=?", (name,))
    return cur.fetchone() is not None


def index_exists(conn, name: str) -> bool:
    cur = conn.execute("SELECT name FROM sqlite_master WHERE type='index' AND name=?", (name,))
    return cur.fetchone() is not None


def load_sqlite_vec(conn):
    """Загружает sqlite-vec расширение в соединение."""
    try:
        import sqlite_vec
        conn.enable_load_extension(True)
        sqlite_vec.load(conn)
        conn.enable_load_extension(False)
        return True
    except Exception as e:
        log(f"⚠️  sqlite-vec не загружен: {e}")
        return False


def vec_to_blob(vec_str: str) -> bytes:
    """Конвертирует pgvector-строку '[-0.1,0.2,...]' в BLOB для sqlite-vec."""
    floats = [float(x) for x in vec_str.strip("[]").split(",")]
    return struct.pack(f"{len(floats)}f", *floats)


# ─── Шаги ──────────────────────────────────────────────────────────────

def step1_nanobot_structure(conn):
    """Проверяет/создаёт структуру nanobot 0.4."""
    ok = True
    for name, ddl in NANOBOT_TABLES.items():
        if not table_exists(conn, name):
            log(f"📦 Таблица {name} — создаю")
            conn.execute(ddl)
            ok = False
        else:
            log(f"✅ Таблица {name} — есть")
    for name, ddl in NANOBOT_INDEXES.items():
        if not index_exists(conn, name):
            log(f"📦 Индекс {name} — создаю")
            conn.execute(ddl)
            ok = False
        else:
            log(f"✅ Индекс {name} — есть")
    return ok


def step2_extra_structure(conn):
    """Создаёт FTS5, chunks, worker_state, индексы, vec0."""
    # chunks
    if not table_exists(conn, "chunks"):
        log("📦 Создаю таблицу chunks")
        conn.execute(CHUNKS_TABLE)
    else:
        log("✅ Таблица chunks — есть")

    # worker_state
    if not table_exists(conn, "worker_state"):
        log("📦 Создаю таблицу worker_state")
        conn.execute(WORKER_STATE_TABLE)
    else:
        log("✅ Таблица worker_state — есть")

    # embedding_errors
    if not table_exists(conn, "embedding_errors"):
        log("📦 Создаю таблицу embedding_errors")
        conn.execute(EMBEDDING_ERRORS_TABLE)
    else:
        log("✅ Таблица embedding_errors — есть")

    # FTS5
    if not table_exists(conn, "memories_fts"):
        log("📦 Создаю FTS5 таблицу memories_fts")
        conn.execute(FTS5_TABLE)
    else:
        log("✅ FTS5 таблица memories_fts — есть")

    # Триггеры FTS5
    for trig_name, trig_ddl in [
        ("memories_ai", FTS5_TRIGGER_INSERT),
        ("memories_ad", FTS5_TRIGGER_DELETE),
        ("memories_au", FTS5_TRIGGER_UPDATE),
    ]:
        if not trigger_exists(conn, trig_name):
            log(f"📦 Создаю триггер {trig_name}")
            conn.execute(trig_ddl)
        else:
            log(f"✅ Триггер {trig_name} — есть")

    # Дополнительные индексы
    for idx_ddl in EXTRA_INDEXES:
        idx_name = idx_ddl.split()[5].strip("()")
        if not index_exists(conn, idx_name):
            log(f"📦 Создаю индекс {idx_name}")
            conn.execute(idx_ddl)
        else:
            log(f"✅ Индекс {idx_name} — есть")

    # sqlite-vec: таблица векторов
    vec_loaded = load_sqlite_vec(conn)
    if vec_loaded:
        if not table_exists(conn, "vec_chunks"):
            log("📦 Создаю vec0 таблицу vec_chunks")
            conn.execute("CREATE VIRTUAL TABLE vec_chunks USING vec0(embedding float[1024])")
        else:
            log("✅ vec0 таблица vec_chunks — есть")
    else:
        log("⚠️  vec_chunks не создана — sqlite-vec не загружен")

    conn.commit()


def step3_rebuild_fts(conn):
    """Перестраивает FTS5 из memories."""
    log("🔄 Перестраиваю FTS5 из memories...")
    conn.execute("DELETE FROM memories_fts")
    conn.execute("""
        INSERT INTO memories_fts(rowid, content)
        SELECT id, content FROM memories WHERE content IS NOT NULL
    """)
    conn.commit()
    cur = conn.execute("SELECT COUNT(*) FROM memories_fts")
    log(f"  FTS5: {cur.fetchone()[0]} записей")


def step4_import_from_pg(conn, rebuild: bool = False):
    """Импортирует memories и chunks (с эмбеддингами) из PostgreSQL."""
    try:
        import psycopg2
    except ImportError:
        log("❌ psycopg2 не установлен. Установи: pip install psycopg2-binary")
        return

    pg_schema = os.environ.get("PGSCHEMA", "memory_lana")
    pg_conn = psycopg2.connect(
        dbname=os.environ.get("PGDATABASE", "family_sessions"),
        user=os.environ.get("PGUSER", "lana"),
        password=os.environ.get("PGPASSWORD", ""),
        host=os.environ.get("PGHOST", "localhost"),
        port=os.environ.get("PGPORT", "5432"),
    )
    pg_cur = pg_conn.cursor()

    # ── 4a. Импорт memories ──────────────────────────────────────────
    pg_cur.execute(f"SELECT COUNT(*) FROM {pg_schema}.memories")
    pg_count = pg_cur.fetchone()[0]
    cur = conn.execute("SELECT COUNT(*) FROM memories")
    sqlite_count = cur.fetchone()[0]
    log(f"\n📊 Memories: PostgreSQL={pg_count}, SQLite={sqlite_count}")

    if rebuild:
        log("🗑️ REBUILD: очищаю memories, chunks, FTS, vec_chunks")
        conn.execute("DELETE FROM chunks")
        conn.execute("DELETE FROM embedding_errors")
        conn.execute("DELETE FROM memories_fts")
        conn.execute("DELETE FROM memories")
        conn.execute("DELETE FROM worker_state")
        if table_exists(conn, "vec_chunks"):
            conn.execute("DELETE FROM vec_chunks")
        conn.commit()
        sqlite_count = 0

    if sqlite_count < pg_count:
        BATCH = 500
        offset = sqlite_count
        total = 0
        t0 = time.time()

        def to_json(val):
            if val is None:
                return None
            if isinstance(val, (dict, list)):
                return json.dumps(val, ensure_ascii=False)
            return str(val)

        while offset < pg_count:
            pg_cur.execute(f"""
                SELECT id, session_key, seq, role, content, timestamp, tool_calls, extra
                FROM {pg_schema}.memories
                ORDER BY id LIMIT %s OFFSET %s
            """, (BATCH, offset))
            rows = pg_cur.fetchall()
            if not rows:
                break
            clean = [(r[0], r[1], r[2], r[3], r[4], r[5], to_json(r[6]), to_json(r[7])) for r in rows]
            conn.executemany("""
                INSERT OR IGNORE INTO memories (id, session_key, seq, role, content, timestamp, tool_calls, extra)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """, clean)
            conn.commit()
            total += len(rows)
            offset += len(rows)
            if total % 5000 == 0:
                log(f"  memories: {total}/{pg_count - sqlite_count}...")

        log(f"✅ Memories: {total} записей за {time.time()-t0:.0f}s")
        step3_rebuild_fts(conn)
    else:
        log("✅ Memories уже импортированы")

    # ── 4b. Импорт chunks с эмбеддингами ─────────────────────────────
    pg_cur.execute(f"SELECT COUNT(*) FROM {pg_schema}.chunks")
    pg_chunks = pg_cur.fetchone()[0]
    cur = conn.execute("SELECT COUNT(*) FROM chunks")
    sqlite_chunks = cur.fetchone()[0]
    log(f"\n📊 Chunks: PostgreSQL={pg_chunks}, SQLite={sqlite_chunks}")

    vec_ok = table_exists(conn, "vec_chunks")

    if sqlite_chunks < pg_chunks:
        BATCH = 200
        offset = sqlite_chunks
        total = 0
        t0 = time.time()

        while offset < pg_chunks:
            pg_cur.execute(f"""
                SELECT id, session_key, message_id_from, message_id_to, chunk_no,
                       roles, ts_from, ts_to, kind, chunk_seq, question, lang,
                       content, content_raw, embedding::text, model, rules_version,
                       created_at
                FROM {pg_schema}.chunks
                ORDER BY id LIMIT %s OFFSET %s
            """, (BATCH, offset))
            rows = pg_cur.fetchall()
            if not rows:
                break

            # Вставка в chunks (текстовые данные)
            chunk_rows = []
            vec_rows = []
            for r in rows:
                chunk_rows.append((
                    r[0], r[1], r[2], r[3], r[4],
                    str(r[5]) if r[5] else None,  # roles (text[])
                    str(r[6]) if r[6] else None,  # ts_from
                    str(r[7]) if r[7] else None,  # ts_to
                    r[8], r[9], r[10], r[11], r[12], r[13],
                    r[14],  # embedding (text)
                    r[15], r[16],  # model, rules_version
                    str(r[17]) if r[17] else None,  # created_at
                ))
                if vec_ok and r[14]:
                    vec_rows.append((r[0], vec_to_blob(r[14])))

            conn.executemany("""
                INSERT OR IGNORE INTO chunks
                    (id, session_key, message_id_from, message_id_to, chunk_no,
                     roles, ts_from, ts_to, kind, chunk_seq, question, lang,
                     content, content_raw, embedding, model, rules_version, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, chunk_rows)

            # Вставка в vec_chunks (только векторы)
            if vec_rows:
                conn.executemany("""
                    INSERT OR IGNORE INTO vec_chunks(rowid, embedding) VALUES (?, ?)
                """, vec_rows)

            conn.commit()
            total += len(rows)
            offset += len(rows)
            if total % 1000 == 0:
                log(f"  chunks: {total}/{pg_chunks - sqlite_chunks}...")

        log(f"✅ Chunks: {total} записей за {time.time()-t0:.0f}s")
    else:
        log("✅ Chunks уже импортированы")

    # ── 4c. worker_state ─────────────────────────────────────────────
    cur = conn.execute("SELECT COALESCE(MAX(id), 0) FROM memories")
    max_id = cur.fetchone()[0]
    conn.execute("""
        INSERT OR REPLACE INTO worker_state (worker_id, last_processed_id, rules_version)
        VALUES ('raw-v2', ?, 'v2-snake')
    """, (max_id,))
    conn.commit()
    log(f"✅ worker_state: last_processed_id={max_id}")

    pg_cur.close()
    pg_conn.close()


# ─── CLI ───────────────────────────────────────────────────────────────
def main():
    ap = argparse.ArgumentParser(description="Полная инициализация SQLite для nanobot 0.4")
    ap.add_argument("--import-pg", action="store_true", help="Импортировать данные из PostgreSQL")
    ap.add_argument("--rebuild", action="store_true", help="Очистить и пересоздать всё")
    ap.add_argument("--rebuild-fts", action="store_true", help="Перестроить FTS из memories")
    ap.add_argument("--pg-schema", default="", help="Схема в PostgreSQL (или PGSCHEMA env)")
    ap.add_argument("--sqlite-path", default="", help="Путь к SQLite БД (или SQLITE_PATH env)")
    ap.add_argument("--owner", default="", help="Пользователь для chown после создания (напр. ubuntu)")
    args = ap.parse_args()

    # Определяем путь к БД
    global SQLITE_PATH
    SQLITE_PATH = resolve_sqlite_path(args.sqlite_path)
    if not SQLITE_PATH:
        print("❌ SQLITE_PATH не указан и база не найдена", file=sys.stderr)
        sys.exit(1)
    if args.pg_schema:
        os.environ["PGSCHEMA"] = args.pg_schema

    log(f"SQLite: {SQLITE_PATH}")
    conn = sqlite3.connect(SQLITE_PATH)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")

    # Шаг 1: структура nanobot
    log("\n🔍 Шаг 1: Структура nanobot 0.4")
    step1_nanobot_structure(conn)
    conn.execute("PRAGMA user_version = 6")
    log("  ✅ user_version = 6")

    # Шаг 2: доп. структура (FTS5, vec0, chunks, индексы)
    log("\n🔧 Шаг 2: Дополнительная структура")
    step2_extra_structure(conn)

    # Шаг 3: импорт
    if args.import_pg:
        log("\n📥 Шаг 3: Импорт из PostgreSQL")
        step4_import_from_pg(conn, rebuild=args.rebuild)
    elif args.rebuild_fts:
        log("\n🔄 Перестройка FTS")
        step3_rebuild_fts(conn)

    # Итог
    log("\n📊 Итог:")
    for tbl in ["sessions", "messages", "memories", "memories_fts",
                 "chunks", "vec_chunks", "worker_state"]:
        try:
            cur = conn.execute(f"SELECT COUNT(*) FROM {tbl}")
            log(f"  {tbl}: {cur.fetchone()[0]}")
        except Exception as e:
            log(f"  {tbl}: {e}")

    # Проверка векторного поиска
    if table_exists(conn, "vec_chunks"):
        cur = conn.execute("SELECT COUNT(*) FROM vec_chunks")
        cnt = cur.fetchone()[0]
        if cnt > 0:
            log("\n🔬 Проверка векторного поиска:")
            cur = conn.execute("""
                SELECT rowid, distance FROM vec_chunks
                WHERE embedding MATCH (SELECT embedding FROM vec_chunks LIMIT 1)
                AND k = 3
            """)
            for r in cur.fetchall():
                log(f"  rowid={r[0]}, distance={r[1]:.4f}")

    conn.close()

    # chown, если указан --owner
    if args.owner:
        import subprocess
        owner = args.owner
        for f in [SQLITE_PATH, SQLITE_PATH + "-wal", SQLITE_PATH + "-shm"]:
            if os.path.exists(f):
                subprocess.run(["chown", owner, f], check=False)
        log(f"✅ Владелец изменён на {owner}")

    log("\n✅ Готово!")


if __name__ == "__main__":
    main()
