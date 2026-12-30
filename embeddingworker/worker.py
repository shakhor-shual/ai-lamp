#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Воркер эмбеддинга для векторной памяти (bge-m3 + pgvector).

Читает сообщения из (схема).memories, режет на чанки и
считает эмбеддинги через bge-m3 (llama-server).

Таблица chunks имеет расширенную схему:
  id, session_key, message_id_from, message_id_to,
  roles (text[]), ts_from, ts_to, kind, chunk_seq,
  question, lang, content, content_raw, embedding (vector(1024)),
  model, rules_version, created_at

Режимы:
  --watch         инкрементальный цикл, каждые POLLINTERVAL сек
  --once          один проход (опционально --limit N)
  --rebuild       полная перестройка (TRUNCATE chunks/errors, с нуля)

Env:
  PGHOST, PGPORT, PGUSER, PGPASSWORD, PGDB, PGSCHEMA
  PGMSGTABLE      (default: memories)
  EMBEDURLS       запятая: primary,fallback
  EMBEDDERNAME    (worker102|worker104|fox)
  WINDOWMIN       мин. токенов в чанке (default 300)
  WINDOWMAX       макс. токенов в чанке (default 500)
  OVERLAP         доля перекрытия (default 0.3)
  USERMIN         мин. длина сообщения (default 30)
  BATCHSIZE       текстов на запрос эмбеддинга (default 16)
  POLLINTERVAL    сек (default 30)
  MAXATTEMPTS     попыток на чанк (default 3)

Путь: /home/ubuntu/FAMILY/shared/embeddingworker/
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

import psycopg2
import psycopg2.extras

# ─── Статическая карта машин ──────────────────────────────────────────
EMBEDDER_MACHINES = {
    "fox":        "http://127.0.0.1:8788",
    "worker102":  "http://192.168.0.102:8785",
    "worker104":  "http://192.168.0.104:8785",
}

# ─── Конфиг из env ─────────────────────────────────────────────────────
SCHEMA = os.environ.get("PGSCHEMA", "lana").lower()
MSGTABLE = os.environ.get("PGMSGTABLE", "memories").lower()

EMBEDURLS_ENV = os.environ.get("EMBEDURLS")
EMBEDURLS = [u.strip().rstrip("/") for u in EMBEDURLS_ENV.split(",") if u.strip()] if EMBEDURLS_ENV else []

WINDOW_MIN = int(os.environ.get("WINDOWMIN", "300"))
WINDOW_MAX = int(os.environ.get("WINDOWMAX", "500"))
OVERLAP = float(os.environ.get("OVERLAP", "0.3"))
USER_MIN = int(os.environ.get("USERMIN", "30"))
BATCH_SIZE = int(os.environ.get("BATCHSIZE", "16"))
POLL_INTERVAL = int(os.environ.get("POLLINTERVAL", "30"))
MAX_ATTEMPTS = int(os.environ.get("MAXATTEMPTS", "3"))
RULES_VERSION = os.environ.get("RULESVERSION", "v1")

PG_HOST = os.environ.get("PGHOST", "localhost")
PG_PORT = os.environ.get("PGPORT", "5432")
PG_USER = os.environ.get("PGUSER", "lana_user")
PG_PASSWORD = os.environ.get("PGPASSWORD", "lana_2026_trust")
PG_DB = os.environ.get("PGDB", "family_sessions")
EMBED_DIM = 1024

MODEL_NAME = os.environ.get("EMBEDMODEL", "bge-m3-q4_k_m")
LANG = os.environ.get("EMBEDLANG", "ru")


# ─── SQL ────────────────────────────────────────────────────────────────
INIT_SQL = """
CREATE TABLE IF NOT EXISTS {schema}.chunks (
    id               BIGSERIAL PRIMARY KEY,
    session_key      TEXT NOT NULL DEFAULT '',
    message_id_from  BIGINT NOT NULL,
    message_id_to    BIGINT NOT NULL,
    roles            TEXT[] NOT NULL DEFAULT '{{}}',
    ts_from          TIMESTAMPTZ NOT NULL DEFAULT now(),
    ts_to            TIMESTAMPTZ NOT NULL DEFAULT now(),
    kind             TEXT NOT NULL DEFAULT 'thought',
    chunk_no         INTEGER NOT NULL DEFAULT 0,
    chunk_seq        INTEGER NOT NULL DEFAULT 0,
    question         TEXT,
    lang             TEXT NOT NULL DEFAULT 'ru',
    content          TEXT NOT NULL,
    content_raw      TEXT,
    embedding        vector({dim}) NOT NULL,
    model            TEXT NOT NULL DEFAULT '{model}',
    rules_version    TEXT NOT NULL DEFAULT 'v1',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_chunk_{schema} UNIQUE (session_key, message_id_from, message_id_to, rules_version)
);
CREATE INDEX IF NOT EXISTS idx_chunks_{schema}_hnsw ON {schema}.chunks USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_chunks_{schema}_msg_to ON {schema}.chunks (message_id_to);
CREATE INDEX IF NOT EXISTS idx_chunks_{schema}_session ON {schema}.chunks (session_key, chunk_seq);
CREATE INDEX IF NOT EXISTS idx_chunks_{schema}_kind ON {schema}.chunks (kind);

CREATE TABLE IF NOT EXISTS {schema}.embedding_errors (
    id               BIGSERIAL PRIMARY KEY,
    message_id_from  BIGINT NOT NULL,
    message_id_to    BIGINT NOT NULL,
    content_hash     TEXT NOT NULL,
    error_sample     TEXT,
    error            TEXT NOT NULL,
    attempts         INT NOT NULL DEFAULT 1,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_error_{schema} UNIQUE (content_hash)
);

CREATE TABLE IF NOT EXISTS {schema}.worker_state (
    worker_id          TEXT PRIMARY KEY,
    last_processed_id  BIGINT NOT NULL DEFAULT 0,
    rules_version      TEXT NOT NULL DEFAULT 'v1',
    last_run_at        TIMESTAMPTZ,
    stats              JSONB NOT NULL DEFAULT '{{}}'::jsonb,
    last_error         TEXT
);
"""


def get_conn():
    return psycopg2.connect(
        host=PG_HOST, port=PG_PORT, dbname=PG_DB,
        user=PG_USER, password=PG_PASSWORD,
        connect_timeout=5,
    )


def init_schema(conn):
    sql = INIT_SQL.format(schema=SCHEMA, dim=EMBED_DIM, model=MODEL_NAME)
    with conn.cursor() as cur:
        for stmt in sql.split(";"):
            stmt = stmt.strip()
            if stmt:
                try:
                    cur.execute(stmt)
                except Exception as e:
                    print(f"  init: {e}", file=sys.stderr)
        conn.commit()
    print(f"  schema {SCHEMA} — таблицы готовы")


def get_worker_state(conn):
    with conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor) as cur:
        cur.execute(
            "SELECT last_processed_id, rules_version, stats "
            "FROM {}.worker_state WHERE worker_id = 'raw-v1'".format(SCHEMA)
        )
        row = cur.fetchone()
        if row:
            return row["last_processed_id"], row["rules_version"], (row["stats"] or {})
        return 0, RULES_VERSION, {}


def save_worker_state(conn, last_id, stats_dict, error=None):
    stats_json = json.dumps(stats_dict)
    with conn.cursor() as cur:
        if error:
            cur.execute(
                "INSERT INTO {}.worker_state (worker_id, last_processed_id, rules_version, "
                "last_run_at, stats, last_error) "
                "VALUES ('raw-v1', %s, %s, now(), %s::jsonb, %s) "
                "ON CONFLICT (worker_id) DO UPDATE SET "
                "last_processed_id = EXCLUDED.last_processed_id, "
                "rules_version = EXCLUDED.rules_version, "
                "last_run_at = now(), stats = EXCLUDED.stats, "
                "last_error = EXCLUDED.last_error".format(SCHEMA),
                (last_id, RULES_VERSION, stats_json, error),
            )
        else:
            cur.execute(
                "INSERT INTO {}.worker_state (worker_id, last_processed_id, rules_version, "
                "last_run_at, stats) "
                "VALUES ('raw-v1', %s, %s, now(), %s::jsonb) "
                "ON CONFLICT (worker_id) DO UPDATE SET "
                "last_processed_id = EXCLUDED.last_processed_id, "
                "rules_version = EXCLUDED.rules_version, "
                "last_run_at = now(), stats = EXCLUDED.stats".format(SCHEMA),
                (last_id, RULES_VERSION, stats_json),
            )
    conn.commit()


# ─── Чтение сообщений ──────────────────────────────────────────────────
def fetch_messages(conn, from_id, limit=500):
    with conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor) as cur:
        cur.execute(
            "SELECT id, role, content, session_key, timestamp "
            "FROM {}.{} WHERE id > %s ORDER BY id LIMIT %s".format(SCHEMA, MSGTABLE),
            (from_id, limit),
        )
        return cur.fetchall()


def fetch_range(conn):
    with conn.cursor() as cur:
        cur.execute("SELECT min(id), max(id) FROM {}.{}".format(SCHEMA, MSGTABLE))
        row = cur.fetchone()
        return row[0] or 0, row[1] or 0


# ─── Чанкинг ───────────────────────────────────────────────────────────
def estimate_tokens(text: str) -> int:
    return max(1, len(text) // 4)


def chunk_message(msg: dict) -> list:
    text = (msg.get("content") or "").strip()
    if not text:
        return []

    ts = msg.get("timestamp") or datetime.now(timezone.utc)
    sk = msg.get("session_key") or ""
    role = (msg.get("role") or "user").lower()

    total_tokens = estimate_tokens(text)
    if total_tokens <= WINDOW_MAX:
        return [{
            "session_key": sk,
            "message_id_from": msg["id"],
            "message_id_to": msg["id"],
            "chunk_no": 0,
            "roles": [role],
            "kind": "user" if role == "user" else "thought",
            "lang": LANG,
            "ts_from": ts,
            "ts_to": ts,
            "question": text if role == "user" and text.endswith("?") else None,
            "content": text,
            "content_raw": None,
        }]

    # Символьное окно с перекрытием
    chunk_chars_target = (WINDOW_MIN + WINDOW_MAX)  # ~4 символа на токен
    overlap_chars = int(chunk_chars_target * OVERLAP)

    chunks = []
    pos = 0
    text_len = len(text)
    cno = 0

    while pos < text_len:
        end = min(pos + chunk_chars_target, text_len)
        if end < text_len:
            cut = max(
                text.rfind(". ", pos, end),
                text.rfind("! ", pos, end),
                text.rfind("? ", pos, end),
                text.rfind("\n", pos, end),
            )
            if cut > pos:
                end = cut + 1
            else:
                cut = text.rfind(" ", pos, end)
                if cut > pos:
                    end = cut

        chunk_text = text[pos:end].strip()
        if chunk_text:
            tokens = estimate_tokens(chunk_text)
            if tokens >= WINDOW_MIN or cno == 0:
                chunks.append({
                    "session_key": sk,
                    "message_id_from": msg["id"],
                    "message_id_to": msg["id"],
                    "chunk_no": cno,
                    "roles": [role],
                    "kind": "user" if role == "user" else "thought",
                    "lang": LANG,
                    "ts_from": ts,
                    "ts_to": ts,
                    "question": chunk_text if role == "user" and "?" in chunk_text else None,
                    "content": chunk_text,
                    "content_raw": None,
                })
                cno += 1

        step = max(end - pos - overlap_chars, chunk_chars_target // 4)
        pos += max(step, 1)

    return chunks


def filter_message(msg: dict) -> bool:
    role = (msg.get("role") or "").lower()
    content = (msg.get("content") or "").strip()

    if role == "tool":
        return False
    if role == "think" and len(content) < 50:
        return False
    if role == "assistant" and len(content) < USER_MIN:
        return False
    if role == "user" and len(content) < USER_MIN:
        return False
    return True


# ─── Эмбеддинг ─────────────────────────────────────────────────────────
def resolve_embed_urls(args_embedder: str = None) -> list:
    if EMBEDURLS:
        return EMBEDURLS

    name = args_embedder or os.environ.get("EMBEDDERNAME") or ""
    if name and name in EMBEDDER_MACHINES:
        url = EMBEDDER_MACHINES[name]
        print(f"  эмбеддер (карта): {url}")
        return [url]

    try:
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        import ensureembedder  # noqa
        url, _ = ensureembedder.ensure(name or None, SCHEMA)
        if url:
            print(f"  эмбеддер (ensure): {url}")
            return [url]
    except Exception as e:
        print(f"  ensureembedder: {e}", file=sys.stderr)

    url = EMBEDDER_MACHINES.get("fox", "http://127.0.0.1:8788")
    print(f"  эмбеддер (fallback): {url}")
    return [url]


def embed_chunks(urls: list, texts: list) -> list:
    if not texts:
        return []
    for url in urls:
        try:
            payload = json.dumps({"input": texts, "model": "bge-m3"}).encode("utf-8")
            req = urllib.request.Request(
                f"{url}/v1/embeddings",
                data=payload,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=120) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            if "data" not in data:
                continue
            vectors = []
            for item in sorted(data["data"], key=lambda x: x.get("index", 0)):
                vectors.append(item["embedding"])
            return vectors
        except Exception as e:
            print(f"  embed {url}: {e}", file=sys.stderr)
            continue
    return []


# ─── Сохранение чанков ─────────────────────────────────────────────────
INSERT_CHUNK_SQL = """
INSERT INTO {schema}.chunks
    (session_key, message_id_from, message_id_to, chunk_no, chunk_seq, roles,
     kind, lang, ts_from, ts_to, question, content, content_raw,
     embedding, model, rules_version, updated_at)
VALUES (%(session_key)s, %(message_id_from)s, %(message_id_to)s, %(chunk_no)s, %(chunk_no)s,
        %(roles)s::text[], %(kind)s, %(lang)s,
        %(ts_from)s, %(ts_to)s, %(question)s, %(content)s, %(content_raw)s,
        %(embedding)s::vector, %(model)s, %(rules_version)s, now())
"""


def insert_chunks(conn, chunks: list, vectors: list) -> int:
    if not chunks or not vectors:
        return 0
    if len(chunks) != len(vectors):
        print(f"  insert: len mismatch ({len(chunks)} vs {len(vectors)})", file=sys.stderr)
        return 0

    sql = INSERT_CHUNK_SQL.format(schema=SCHEMA)
    inserted = 0
    with conn.cursor() as cur:
        for chunk, vec in zip(chunks, vectors):
            vec_str = "[" + ",".join(f"{v:.8f}" for v in vec) + "]"
            params = {
                "session_key": chunk["session_key"],
                "message_id_from": chunk["message_id_from"],
                "message_id_to": chunk["message_id_to"],
                "chunk_no": chunk["chunk_no"],
                "roles": chunk["roles"],
                "kind": chunk["kind"],
                "lang": chunk["lang"],
                "ts_from": chunk["ts_from"],
                "ts_to": chunk["ts_to"],
                "question": chunk["question"],
                "content": chunk["content"],
                "content_raw": chunk["content_raw"],
                "embedding": vec_str,
                "model": MODEL_NAME,
                "rules_version": RULES_VERSION,
            }
            try:
                cur.execute(sql, params)
                inserted += 1
            except Exception as e:
                print(f"  insert: {e}", file=sys.stderr)
                conn.rollback()  # сбрасываем aborted transaction
                try:
                    ch_hash = hashlib.md5(chunk["content"].encode()).hexdigest()[:12]
                    cur.execute(
                        "INSERT INTO {}.embedding_errors "
                        "(message_id_from, message_id_to, content_hash, error, attempts) "
                        "VALUES (%s, %s, %s, %s, 1) "
                        "ON CONFLICT (content_hash) DO UPDATE SET attempts = embedding_errors.attempts + 1"
                        .format(SCHEMA),
                        (chunk["message_id_from"], chunk["message_id_to"], ch_hash, str(e)[:500]),
                    )
                    conn.commit()
                except Exception:
                    conn.rollback()
    conn.commit()
    return inserted


# ─── Retry ошибок ──────────────────────────────────────────────────────
def retry_errors(conn, embed_urls: list) -> dict:
    with conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor) as cur:
        cur.execute(
            "SELECT e.id, e.message_id_from, e.message_id_to, e.content_hash, e.attempts "
            "FROM {}.embedding_errors e "
            "WHERE e.attempts < %s ORDER BY e.id LIMIT 100".format(SCHEMA),
            (MAX_ATTEMPTS,),
        )
        errors = cur.fetchall()

    if not errors:
        return {"retried": 0, "fixed": 0, "failed": 0}

    stats = {"retried": len(errors), "fixed": 0, "failed": 0}
    for err in errors:
        with conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor) as cur:
            cur.execute(
                "SELECT id, role, content, session_key, timestamp "
                "FROM {}.{} WHERE id = %s".format(SCHEMA, MSGTABLE),
                (err["message_id_to"],),
            )
            msg = cur.fetchone()
        if not msg:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM {}.embedding_errors WHERE id = %s".format(SCHEMA), (err["id"],))
            conn.commit()
            stats["fixed"] += 1
            continue

        chunks = chunk_message(msg)
        if not chunks:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM {}.embedding_errors WHERE id = %s".format(SCHEMA), (err["id"],))
            conn.commit()
            stats["fixed"] += 1
            continue

        texts = [c["content"] for c in chunks]
        vectors = embed_chunks(embed_urls, texts)
        if vectors and insert_chunks(conn, chunks, vectors) > 0:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM {}.embedding_errors WHERE id = %s".format(SCHEMA), (err["id"],))
            conn.commit()
            stats["fixed"] += 1
        else:
            with conn.cursor() as cur:
                cur.execute(
                    "UPDATE {}.embedding_errors SET attempts = attempts + 1 WHERE id = %s".format(SCHEMA),
                    (err["id"],),
                )
            conn.commit()
            stats["failed"] += 1
    return stats


# ─── Основной проход ───────────────────────────────────────────────────
def run_pass(conn, embed_urls: list, limit: int = 500) -> dict:
    last_id, _, _ = get_worker_state(conn)
    messages = fetch_messages(conn, last_id, limit)
    if not messages:
        return {"read": 0, "filtered": 0, "chunks": 0, "embedded": 0, "errors": 0}

    filtered_msgs = [m for m in messages if filter_message(m)]
    filtered_count = len(messages) - len(filtered_msgs)

    all_chunks = []
    for msg in filtered_msgs:
        all_chunks.extend(chunk_message(msg))

    if not all_chunks:
        max_id = max(m["id"] for m in messages)
        save_worker_state(conn, max_id, {
            "read": len(messages), "filtered": filtered_count,
            "chunks": 0, "embedded": 0, "errors": 0,
        })
        return {"read": len(messages), "filtered": filtered_count,
                "chunks": 0, "embedded": 0, "errors": 0}

    embedded_count = 0
    errors = 0
    for i in range(0, len(all_chunks), BATCH_SIZE):
        batch = all_chunks[i:i + BATCH_SIZE]
        texts = [c["content"] for c in batch]
        vectors = embed_chunks(embed_urls, texts)
        if vectors:
            embedded_count += insert_chunks(conn, batch, vectors)
        else:
            for ch in batch:
                ch_hash = hashlib.md5(ch["content"].encode()).hexdigest()[:12]
                with conn.cursor() as cur:
                    cur.execute(
                        "INSERT INTO {}.embedding_errors "
                        "(message_id_from, message_id_to, content_hash, error, attempts) "
                        "VALUES (%s, %s, %s, %s, 1) "
                        "ON CONFLICT (content_hash) DO UPDATE SET attempts = embedding_errors.attempts + 1"
                        .format(SCHEMA),
                        (ch["message_id_from"], ch["message_id_to"], ch_hash, "batch failed"),
                    )
                    conn.commit()
                errors += 1

    max_id = max(m["id"] for m in messages)
    save_worker_state(conn, max_id, {
        "read": len(messages), "filtered": filtered_count,
        "chunks": len(all_chunks), "embedded": embedded_count,
        "errors": errors,
    })
    return {
        "read": len(messages), "filtered": filtered_count,
        "chunks": len(all_chunks), "embedded": embedded_count,
        "errors": errors,
    }


# ─── Режимы ────────────────────────────────────────────────────────────
def mode_rebuild(args):
    conn = get_conn()
    embed_urls = resolve_embed_urls(args.embedder)
    print(f"  эмбеддер: {embed_urls}")

    with conn.cursor() as cur:
        cur.execute("TRUNCATE {}.chunks RESTART IDENTITY CASCADE".format(SCHEMA))
        cur.execute("TRUNCATE {}.embedding_errors RESTART IDENTITY CASCADE".format(SCHEMA))
        cur.execute("DELETE FROM {}.worker_state".format(SCHEMA))
        conn.commit()
    print("  таблицы очищены, позиция сброшена")

    start = time.time()
    total = {"read": 0, "filtered": 0, "chunks": 0, "embedded": 0, "errors": 0}
    last_report = time.time()

    while True:
        stats = run_pass(conn, embed_urls, 500)
        for k in total:
            total[k] += stats[k]
        if stats["read"] == 0:
            break
        if time.time() - last_report >= 10:
            print(f"  {total['chunks']} чанков (r{total['read']} e{total['embedded']} err{total['errors']})"
                  f" — {int(time.time() - start)}s")
            last_report = time.time()

    retry = retry_errors(conn, embed_urls)
    total["errors"] -= retry.get("fixed", 0)
    elapsed = time.time() - start
    print(f"  REBUILD за {int(elapsed)}s: {json.dumps(total)}")
    print(f"  добито ошибок: {retry.get('fixed', 0)}")

    _shutdown(SCHEMA)
    conn.close()


def mode_once(args):
    conn = get_conn()
    embed_urls = resolve_embed_urls(args.embedder)
    limit = args.limit or 500
    stats = run_pass(conn, embed_urls, limit)
    print(f"  проход: {json.dumps(stats)}")
    retry = retry_errors(conn, embed_urls)
    print(f"  retry: {json.dumps(retry)}")
    _shutdown(SCHEMA)
    conn.close()


def mode_watch(args):
    conn = get_conn()
    embed_urls = resolve_embed_urls(args.embedder)
    print(f"  watch: каждые {POLL_INTERVAL}s")
    try:
        while True:
            stats = run_pass(conn, embed_urls, 500)
            if stats["read"] > 0:
                print(f"  [{SCHEMA}] +{stats['chunks']} чанков ({stats['read']} msgs)")
                retry = retry_errors(conn, embed_urls)
                if retry.get("retried", 0) > 0:
                    print(f"  retry: {retry['fixed']}/{retry['retried']}")
            else:
                time.sleep(POLL_INTERVAL)
    except KeyboardInterrupt:
        print("  watch остановлен")
    finally:
        _shutdown(SCHEMA)
        conn.close()


def _shutdown(schema: str):
    try:
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        import ensureembedder  # noqa
        ensureembedder.stop_dynamic(schema)
    except Exception:
        pass


def main():
    parser = argparse.ArgumentParser(description="Воркер эмбеддинга (bge-m3 + pgvector)")
    parser.add_argument("mode", choices=["watch", "once", "rebuild"])
    parser.add_argument("--embedder", default=None, help="worker102 / worker104 / fox")
    parser.add_argument("--limit", type=int, help="лимит сообщений для --once")
    parser.add_argument("--init-only", action="store_true")
    args = parser.parse_args()

    print(f"🚀 [{SCHEMA}] режим: {args.mode}")
    if args.embedder:
        print(f"   embedder: {args.embedder}")

    conn = get_conn()
    init_schema(conn)
    conn.close()

    if args.init_only:
        return

    {"rebuild": mode_rebuild, "once": mode_once, "watch": mode_watch}[args.mode](args)


if __name__ == "__main__":
    main()
