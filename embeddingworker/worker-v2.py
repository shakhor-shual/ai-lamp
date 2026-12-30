#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
worker-v2.py — «питон, ползущий сквозь FIFO» (raw-слой векторной памяти, v2)

Читает поток сообщений из <схема>.memories (посессионно, по id), выстраивает
их на единой токеновой оси сессии, затем режет ось скользящим окном
300–500 токенов с перекрытием 50%. Длинные сообщения режутся внутри,
короткие склеиваются с соседними. На выходе — связные смысловые чанки.

Принципы:
  - «память свята»: запись в БД не зависит от здоровья эмбеддинг-сервиса;
  - идемпотентность: UNIQUE(session_key, message_id_from, message_id_to,
    chunk_no, rules_version) + ON CONFLICT DO UPDATE;
  - посессионность: сессии не смешиваются;
  - порядок внутри сессии — по id, НЕ по timestamp (при реимпорте id надёжнее).

Режимы:
  --once          один проход (опционально --limit N)
  --rebuild       полная перестройка (TRUNCATE + пересбор с нуля)
  --watch         инкрементальный цикл

Env:
  PG_HOST, PG_PORT, PG_USER, PG_PASSWORD, PG_DB, PG_SCHEMA
  PGMSGTABLE      (default: memories)
  EMBEDURLS       запятая: primary,fallback
  WINDOWMIN       мин. токенов в чанке (default 200)
  WINDOWMAX       макс. токенов в чанке (default 500)
  OVERLAP         доля перекрытия (default 0.5)
  BATCHSIZE       текстов на запрос эмбеддинга (default 8)
  MAXATTEMPTS     попыток на чанк (default 3)
  STORERAW        0/1  — сохранять content_raw (default 1)
  LOGFILE         путь лога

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
from collections import OrderedDict
from datetime import datetime, timezone

import psycopg2
import psycopg2.extras

# ─── Конфиг из env ─────────────────────────────────────────────────────
SCHEMA = os.environ.get("PGSCHEMA", "lana").lower()
MSGTABLE = os.environ.get("PGMSGTABLE", "memories").lower()

EMBEDURLS_ENV = os.environ.get("EMBEDURLS")
EMBEDURLS = [u.strip().rstrip("/") for u in EMBEDURLS_ENV.split(",") if u.strip()] \
    if EMBEDURLS_ENV else ["http://127.0.0.1:8788"]

WINDOW_MIN = int(os.environ.get("WINDOWMIN", "200"))
WINDOW_MAX = int(os.environ.get("WINDOWMAX", "500"))
OVERLAP = float(os.environ.get("OVERLAP", "0.5"))
BATCH_SIZE = int(os.environ.get("BATCHSIZE", "8"))
POLL_INTERVAL = int(os.environ.get("POLLINTERVAL", "30"))
MAX_ATTEMPTS = int(os.environ.get("MAXATTEMPTS", "3"))
RULES_VERSION = os.environ.get("RULESVERSION", "v2-snake")
STORE_CONTENT_RAW = os.environ.get("STORERAW", "1") == "1"

PG_HOST = os.environ.get("PGHOST", "localhost")
PG_PORT = os.environ.get("PGPORT", "5432")
PG_USER = os.environ.get("PGUSER", "lana_user")
PG_PASSWORD = os.environ.get("PGPASSWORD", "lana_2026_trust")
PG_DB = os.environ.get("PGDB", "family_sessions")

WORKER_ID = "raw-v2"
MODEL = "bge-m3-q4_k_m"
LANG = os.environ.get("EMBEDLANG", "ru")
EMBED_DIM = 1024
READ_CHUNK = 500

_LOG_FILE = os.environ.get("LOGFILE") or os.path.join(
    os.path.dirname(os.path.abspath(__file__)), f"worker-{SCHEMA}-v2.log"
)


# ─── Очистка текста ────────────────────────────────────────────────────
_MD = re.compile(r"[*_`#]{1,3}|!?\[[^\]]*\]\([^)]*\)|<[^>]+>")
_WS = re.compile(r"[ \t]{2,}")
_EOL = re.compile(r"\n{3,}")
_STT = re.compile(
    r"^(user talked via voice recognition[^\n]*|\[\d{2}:\d{2}(:\d{2})?[^\]]*\])\s*",
    re.I,
)
_CODE_LIKE = re.compile(r"^(def |class |import |from |#!/|# |```|SELECT |CREATE |ALTER |INSERT |UPDATE |DELETE |TRUNCATE )", re.M)


def log(msg):
    line = time.strftime("%Y-%m-%d %H:%M:%S") + f" [{SCHEMA}] {msg}"
    print(line, flush=True)
    try:
        with open(_LOG_FILE, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except OSError:
        pass


def clean_text(raw: str) -> str:
    if not raw:
        return ""
    t = raw.replace("\r\n", "\n").replace("\r", "\n")
    t = _MD.sub("", t)
    t = _STT.sub("", t)
    t = _WS.sub(" ", t)
    t = _EOL.sub("\n\n", t)
    t = t.encode("utf-8", errors="replace").decode("utf-8")
    t = t.strip()
    return t


def detect_lang(text: str) -> str:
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
    """Оценка токенов: для русского ~5 символов/токен, для латиницы ~4."""
    if not text:
        return 0
    letters = [c for c in text if c.isalpha()]
    if not letters:
        return max(1, len(text) // 4)
    cyr = sum(1 for c in letters if "\u0400" <= c <= "\u04FF")
    div = 5 if cyr / len(letters) > 0.5 else 4
    return max(1, len(text) // div)


def looks_like_code(text: str) -> bool:
    return bool(_CODE_LIKE.search(text))


def looks_like_system_prompt(text: str) -> bool:
    return bool(re.search(r"(AGENTS\.md|SOUL\.md|USER\.md|SYSTEM_PROMPT|role\s*=\s*['\"]system['\"])", text, re.I))


# ─── Эмбеддинг ─────────────────────────────────────────────────────────
def embed_texts(texts: list[str], attempts: int = MAX_ATTEMPTS) -> list[list[float]] | None:
    payload = json.dumps({"input": texts}).encode("utf-8")
    last_err = None
    for attempt in range(1, attempts + 1):
        for url in EMBEDURLS:
            try:
                req = urllib.request.Request(
                    url + "/v1/embeddings",
                    data=payload,
                    headers={"Content-Type": "application/json"},
                )
                with urllib.request.urlopen(req, timeout=60) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                return [d["embedding"] for d in data["data"]]
            except (
                urllib.error.URLError, urllib.error.HTTPError,
                TimeoutError, ConnectionError, KeyError, json.JSONDecodeError,
            ) as e:
                last_err = f"{url}: {e}"
        wait = min(2 ** attempt, 30)
        log(f"embed fail ({last_err}), retry {attempt}/{attempts} через {wait}s")
        time.sleep(wait)
    return None


# ─── Загрузка сообщений ────────────────────────────────────────────────
def load_messages(conn, after_id: int, limit: int | None = None, max_id: int | None = None) -> list[dict]:
    if max_id is not None:
        cur = conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor)
        cur.execute(
            f"SELECT id, session_key, role, content, timestamp, extra "
            f"FROM {SCHEMA}.{MSGTABLE} "
            f"WHERE id > %s AND id <= %s AND content IS NOT NULL "
            f"ORDER BY id LIMIT %s",
            (after_id, max_id, limit or READ_CHUNK),
        )
        rows = cur.fetchall()
        cur.close()
        return rows
    cur = conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor)
    cur.execute(
        f"SELECT id, session_key, role, content, timestamp, extra "
        f"FROM {SCHEMA}.{MSGTABLE} "
        f"WHERE id > %s AND content IS NOT NULL "
        f"ORDER BY id LIMIT %s",
        (after_id, limit or READ_CHUNK),
    )
    rows = cur.fetchall()
    cur.close()
    return rows


# ─── Фильтр ────────────────────────────────────────────────────────────
_TOOL_ALLOWLIST = {"web_search", "web_fetch", "read_file", "exec"}


def tool_ok(extra) -> bool:
    if not isinstance(extra, dict):
        return False
    name = extra.get("name", "")
    return name in _TOOL_ALLOWLIST


def passes_filter(role: str, content: str, extra, is_short_user: bool, next_is_assistant: bool) -> bool:
    """Основной фильтр входа в поток.

    user — всегда (контекст диалога).
    assistant — всегда.
    tool — только из белого списка, кроме кода/промптов read_file.
    """
    if role == "assistant":
        return True
    if role == "user":
        return True
    if role == "tool":
        if not tool_ok(extra):
            return False
        name = extra.get("name")
        if name == "read_file" and (looks_like_code(content) or looks_like_system_prompt(content)):
            return False
        return True
    return False


# ─── Селекторы (для обогащения чанков) ─────────────────────────────────
def get_selector(msg: dict) -> str:
    role = msg.get("role")
    extra = msg.get("extra")
    if role == "user":
        return "мне сказали: "
    if role == "assistant":
        return "я подумала и ответила: "
    if role == "tool" and isinstance(extra, dict):
        name = extra.get("name")
        if name == "read_file":
            return "я прочла: "
        if name in ("web_search", "web_fetch"):
            return "я нашла в интернете: "
    return ""


# ─── Сборка чанка ──────────────────────────────────────────────────────
def make_chunk(parts: list) -> dict | None:
    """parts: list[(msg, text)] — сообщение и его очищенный текст в чанке."""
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
        "chunk_no": 0,  # проставляется в build_chunks
        "roles": roles,
        "ts_from": min(m["timestamp"] for m in msgs),
        "ts_to": max(m["timestamp"] for m in msgs),
        "kind": "thought",
        "question": question,
        "lang": detect_lang(content),
        "content": content,
        "content_raw": "\n\n".join(m["content"] for m in msgs) if STORE_CONTENT_RAW else None,
        "model": MODEL,
        "rules_version": RULES_VERSION,
    }


# ─── Сборка чанков — «змея» ───────────────────────────────────────────
def build_chunks(stream: list[dict]) -> list[dict]:
    """stream: list[dict] (все одной сессии, уже по id).

    Склейка по токеновым координатам: каждый текст сообщения получает отрезок
    [start, end) на общей оси сессии, затем режем ось окнами WINDOW_MAX токенов
    с перекрытием OVERLAP. Длинные сообщения режутся внутри.
    """
    segs = []  # (msg, text, start, end)
    pos = 0
    for msg in stream:
        t = clean_text(msg.get("content") or "")
        # Присоединяем reasoning_content / thinking к assistant
        if msg.get("role") == "assistant":
            extra = msg.get("extra") or {}
            r = extra.get("reasoning_content") or extra.get("thinking")
            if r:
                rt = clean_text(r)
                if rt:
                    t = (t + "\n\n[мои размышления]\n" + rt) if t else "[мои размышления]\n" + rt
        if not t:
            continue
        n = count_tokens(t)
        segs.append((msg, t, pos, pos + n))
        pos += n

    if not segs:
        return []
    total = pos

    # Слишком короткая сессия — один чанк целиком
    if total < WINDOW_MIN:
        return [make_chunk([(m, t) for m, t, _, _ in segs])]

    # Окна с перекрытием — «змея»
    chunks = []
    start = 0
    while start < total:
        end = min(start + WINDOW_MAX, total)
        parts = []
        for msg, t, s, e in segs:
            if e <= start or s >= end:
                continue
            # Вырезаем часть текста, попадающую в окно
            t_start = max(0, int((start - s) * len(t) // max(1, e - s))) if s < start else 0
            t_end = min(len(t), int((end - s) * len(t) // max(1, e - s))) if e > end else len(t)
            sub = t[t_start:t_end].strip()
            if sub:
                parts.append((msg, sub))
        ch = make_chunk(parts)
        if ch:
            chunks.append(ch)
        if end >= total:
            break
        start = end - int(WINDOW_MAX * OVERLAP)

    # chunk_no: номер куска в пределах одного (session_key, message_id_from, message_id_to)
    by_key = {}
    for ch in chunks:
        key = (ch["session_key"], ch["message_id_from"], ch["message_id_to"])
        by_key.setdefault(key, []).append(ch)
    for lst in by_key.values():
        for i, ch in enumerate(lst):
            ch["chunk_no"] = i
    return chunks


# ─── Запись в БД ───────────────────────────────────────────────────────
def upsert_chunks(conn, chunks: list[dict], chunk_seq_by_session: dict) -> None:
    with conn.cursor() as cur:
        for ch in chunks:
            if ch is None:
                continue
            seq = chunk_seq_by_session.get(ch["session_key"], 0) + 1
            chunk_seq_by_session[ch["session_key"]] = seq
            cur.execute(
                f"""
                INSERT INTO {SCHEMA}.chunks
                  (session_key, message_id_from, message_id_to, chunk_no, roles,
                   ts_from, ts_to, kind, chunk_seq, question, lang,
                   content, content_raw, embedding, model, rules_version)
                VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)
                ON CONFLICT (session_key, message_id_from, message_id_to, chunk_no, rules_version)
                DO UPDATE SET content=EXCLUDED.content,
                              content_raw=EXCLUDED.content_raw,
                              roles=EXCLUDED.roles,
                              question=EXCLUDED.question,
                              lang=EXCLUDED.lang,
                              embedding=EXCLUDED.embedding,
                              updated_at=now()
                """,
                (
                    ch["session_key"], ch["message_id_from"], ch["message_id_to"],
                    ch["chunk_no"], ch["roles"], ch["ts_from"], ch["ts_to"],
                    ch["kind"], seq, ch["question"], ch["lang"],
                    ch["content"], ch["content_raw"],
                    ch["embedding"], ch["model"], ch["rules_version"],
                ),
            )
        conn.commit()


def record_error(conn, ch: dict, error: str) -> None:
    content_hash = hashlib.sha256((ch.get("content") or "").encode("utf-8")).hexdigest()
    with conn.cursor() as cur:
        cur.execute(
            f"""
            INSERT INTO {SCHEMA}.embedding_errors
              (message_id_from, message_id_to, content_hash, error_sample, error, attempts)
            VALUES (%s,%s,%s,%s,%s,1)
            ON CONFLICT (content_hash)
            DO UPDATE SET attempts=embedding_errors.attempts+1,
                          error=EXCLUDED.error,
                          error_sample=EXCLUDED.error_sample
            """,
            (ch["message_id_from"], ch["message_id_to"], content_hash,
             (ch.get("content") or "")[:200], error),
        )
        conn.commit()


def get_state(conn) -> tuple[int, str]:
    with conn.cursor() as cur:
        cur.execute(
            f"SELECT last_processed_id, rules_version "
            f"FROM {SCHEMA}.worker_state WHERE worker_id=%s",
            (WORKER_ID,),
        )
        row = cur.fetchone()
        if row:
            return row[0], row[1]
        cur.execute(
            f"INSERT INTO {SCHEMA}.worker_state (worker_id, rules_version) "
            f"VALUES (%s,%s) ON CONFLICT DO NOTHING",
            (WORKER_ID, RULES_VERSION),
        )
        conn.commit()
        return 0, RULES_VERSION


def set_state(conn, last_id: int, stats: dict) -> None:
    with conn.cursor() as cur:
        cur.execute(
            f"""
            UPDATE {SCHEMA}.worker_state
            SET last_processed_id=%s, last_run_at=now(), stats=%s,
                rules_version=%s, last_error=NULL
            WHERE worker_id=%s
            """,
            (last_id, json.dumps(stats, ensure_ascii=False), RULES_VERSION, WORKER_ID),
        )
        conn.commit()


def chunk_seq_bases(conn, session_keys: list[str]) -> dict[str, int]:
    out = {}
    if not session_keys:
        return out
    with conn.cursor() as cur:
        for sk in session_keys:
            cur.execute(
                f"SELECT COALESCE(MAX(chunk_seq),0) FROM {SCHEMA}.chunks WHERE session_key=%s",
                (sk,),
            )
            out[sk] = cur.fetchone()[0]
    return out


# ─── Основной проход ───────────────────────────────────────────────────
def run_once(conn, after_id: int, limit: int | None = None, max_id: int | None = None) -> tuple[int, dict]:
    if max_id is not None and after_id >= max_id:
        return after_id, {"read": 0, "filtered": 0, "chunks": 0, "embedded": 0, "errors": 0}

    stats = {"read": 0, "filtered": 0, "chunks": 0, "embedded": 0, "errors": 0}
    rows = load_messages(conn, after_id, limit, max_id)
    if not rows:
        return after_id, stats
    stats["read"] = len(rows)

    # Посессионно
    by_session = OrderedDict()
    for m in rows:
        by_session.setdefault(m["session_key"], []).append(m)

    # Фильтр
    kept = []
    for sk, msgs in by_session.items():
        sorted_msgs = sorted(msgs, key=lambda m: m["id"])
        for i, m in enumerate(sorted_msgs):
            nxt = sorted_msgs[i + 1] if i + 1 < len(sorted_msgs) else None
            is_short = len(m.get("content") or "") < 30
            if passes_filter(
                m["role"], m.get("content") or "", m.get("extra"),
                is_short, nxt is not None and nxt["role"] == "assistant",
            ):
                kept.append(m)
    stats["filtered"] = stats["read"] - len(kept)
    if not kept:
        new_after = max(m["id"] for m in rows)
        set_state(conn, new_after, stats)
        return new_after, stats

    # Склейка посессионно
    kept_by_session = OrderedDict()
    for m in kept:
        kept_by_session.setdefault(m["session_key"], []).append(m)

    all_chunks = []
    for sk, msgs in kept_by_session.items():
        all_chunks.extend(build_chunks(msgs))
    all_chunks = [c for c in all_chunks if c]
    stats["chunks"] = len(all_chunks)
    if not all_chunks:
        new_after = max(m["id"] for m in rows)
        set_state(conn, new_after, stats)
        return new_after, stats

    # Эмбеддинг батчами
    seq_bases = chunk_seq_bases(conn, list(kept_by_session.keys()))
    failed = []
    for i in range(0, len(all_chunks), BATCH_SIZE):
        batch = all_chunks[i:i + BATCH_SIZE]
        vecs = embed_texts([c["content"] for c in batch])
        if vecs is None:
            failed.extend(batch)
            continue
        for c, v in zip(batch, vecs):
            c["embedding"] = v
        upsert_chunks(conn, batch, seq_bases)
        stats["embedded"] += len(batch)
        log(f"  +{len(batch)} чанков (id до {batch[-1]['message_id_to']})")

    for ch in failed:
        record_error(conn, ch, "embedding failed after retries")
        stats["errors"] += 1

    new_after = max(m["id"] for m in rows)
    set_state(conn, new_after, stats)
    return new_after, stats


# ─── Rebuild ────────────────────────────────────────────────────────────
def rebuild(conn, max_id: int | None = None) -> dict:
    log("REBUILD: TRUNCATE chunks/embedding_errors, сброс позиции")
    with conn.cursor() as cur:
        cur.execute(f"TRUNCATE {SCHEMA}.chunks")
        cur.execute(f"TRUNCATE {SCHEMA}.embedding_errors")
        cur.execute(
            f"UPDATE {SCHEMA}.worker_state SET last_processed_id=0 WHERE worker_id=%s",
            (WORKER_ID,),
        )
        conn.commit()
    pos, _ = get_state(conn)
    total = {"read": 0, "filtered": 0, "chunks": 0, "embedded": 0, "errors": 0}
    t0 = time.time()
    while True:
        pos, stats = run_once(conn, pos, max_id=max_id)
        for k in total:
            total[k] += stats[k]
        if stats["read"] == 0:
            break
        log(f"  проход: {stats}")
    log(f"REBUILD завершён за {time.time() - t0:.0f}s: {total}")
    return total


# ─── CLI ────────────────────────────────────────────────────────────────
def main():
    ap = argparse.ArgumentParser(description="Воркер эмбеддинга v2 (змея/FIFO)")
    ap.add_argument("--once", action="store_true", help="Один проход")
    ap.add_argument("--rebuild", action="store_true", help="Полная перестройка")
    ap.add_argument("--watch", action="store_true", help="Инкрементальный цикл")
    ap.add_argument("--limit", type=int, default=READ_CHUNK, help="Лимит записей за проход")
    args = ap.parse_args()

    conn = psycopg2.connect(
        host=PG_HOST, port=PG_PORT,
        user=PG_USER, password=PG_PASSWORD,
        dbname=PG_DB,
    )

    log(f"start worker_id={WORKER_ID} schema={SCHEMA} rules={RULES_VERSION} "
        f"mode={'rebuild' if args.rebuild else 'once' if args.once else 'watch'}")

    # Убедимся, что таблицы существуют
    with conn.cursor() as cur:
        cur.execute(f"SELECT 1 FROM {SCHEMA}.chunks LIMIT 1")
        cur.execute(f"SELECT 1 FROM {SCHEMA}.worker_state LIMIT 1")
    get_state(conn)

    if args.rebuild:
        rebuild(conn)
        return

    if args.once:
        pos, _ = get_state(conn)
        max_id_res = conn.cursor()
        max_id_res.execute(f"SELECT MAX(id) FROM {SCHEMA}.{MSGTABLE}")
        max_id = max_id_res.fetchone()[0]
        max_id_res.close()
        log(f"  last_processed_id={pos}, max(id)={max_id}")
        run_once(conn, pos, limit=args.limit, max_id=max_id)
        return

    if args.watch:
        log(f"  watch mode, poll={POLL_INTERVAL}s")
        while True:
            try:
                pos, _ = get_state(conn)
                max_id_res = conn.cursor()
                max_id_res.execute(f"SELECT MAX(id) FROM {SCHEMA}.{MSGTABLE}")
                max_id = max_id_res.fetchone()[0]
                max_id_res.close()
                if max_id and pos < max_id:
                    run_once(conn, pos, limit=READ_CHUNK, max_id=max_id)
                time.sleep(POLL_INTERVAL)
            except KeyboardInterrupt:
                log("watch stopped by user")
                break
        return

    ap.print_help()


if __name__ == "__main__":
    main()