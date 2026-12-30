#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
search-sqlite.py — поиск по SQLite БД nanobot 0.4.

Использование:
  python3 search-sqlite.py fts <запрос> [--limit N]    # полнотекстовый поиск
  python3 search-sqlite.py vec <запрос> [--limit N]    # векторный поиск (нужен bge-m3)
  python3 search-sqlite.py stats                        # статистика БД
  python3 search-sqlite.py similar <id> [--limit N]    # похожие на чанк по id

Env:
  SQLITE_PATH   — путь к SQLite БД
  EMBED_URL     — URL bge-m3 (по умолч. http://127.0.0.1:8788)
"""

from __future__ import annotations

import argparse
import json
import os
import sqlite3
import struct
import sys
import time
from datetime import datetime

# ─── Путь к БД ─────────────────────────────────────────────────────────
SQLITE_PATH = ""  # заполняется в main
EMBED_URL = os.environ.get("EMBED_URL", "http://127.0.0.1:8788")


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


# ─── SQLite ─────────────────────────────────────────────────────────────
def open_db() -> sqlite3.Connection:
    conn = sqlite3.connect(SQLITE_PATH)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.row_factory = sqlite3.Row
    return conn


def load_vec(conn) -> bool:
    """Загружает sqlite-vec расширение."""
    try:
        import sqlite_vec
        conn.enable_load_extension(True)
        sqlite_vec.load(conn)
        conn.enable_load_extension(False)
        return True
    except Exception as e:
        return False


# ─── Эмбеддинг через bge-m3 ────────────────────────────────────────────
def embed_text(text: str) -> list[float] | None:
    """Получает эмбеддинг текста через bge-m3."""
    import urllib.request
    import json as j

    url = EMBED_URL.rstrip("/") + "/v1/embeddings"
    data = j.dumps({"input": text, "model": "bge-m3"}).encode()
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            result = j.loads(resp.read())
        return result["data"][0]["embedding"]
    except Exception as e:
        print(f"  ⚠️  bge-m3 не отвечает ({e})", file=sys.stderr)
        return None


def vec_to_blob(vec: list[float]) -> bytes:
    return struct.pack(f"{len(vec)}f", *vec)


# ─── Форматирование ─────────────────────────────────────────────────────
def fmt_ts(ts):
    if ts is None:
        return "?"
    return str(ts)[:19]


def print_chunk(r, prefix=""):
    """Печатает одну запись chunks."""
    r = dict(r)  # sqlite3.Row → dict для безопасного доступа
    print(f"{prefix}[chunk={r['id']} | kind={r['kind']} | lang={r['lang']}", end="")
    if "distance" in r:
        d = r['distance']
        # sqlite-vec: L2 distance. Для единичных векторов cos_sim = 1 - d²/2
        cos_sim = 1 - (d * d) / 2
        print(f" | L2={d:.4f} | cos={cos_sim:.4f}", end="")
    if "similarity" in r:
        print(f" | sim={r['similarity']:.3f}", end="")
    print(f" | {fmt_ts(r.get('ts_from'))}]")
    content = (r["content"] or "").strip()
    if content:
        # Печатаем с отступом, обрезая длинные строки
        for line in content.split("\n")[:8]:
            print(f"  {line[:150]}")
        if len(content.split("\n")) > 8:
            print(f"  ... и ещё {len(content.split('\n')) - 8} строк")
    else:
        print("  (пусто)")
    print()


def print_memory(r, prefix=""):
    """Печатает одну запись memories."""
    r = dict(r)  # sqlite3.Row → dict
    role = r.get("role") or "?"
    extra = {}
    try:
        extra = json.loads(r["extra"]) if r.get("extra") else {}
    except (json.JSONDecodeError, TypeError):
        pass

    content = r.get("content") or ""
    if extra.get("reasoning_content"):
        role = "think"
        content = extra["reasoning_content"]

    print(f"{prefix}[id={r['id']} | role={role} | {fmt_ts(r.get('timestamp'))}]")
    text = str(content).strip()
    if text:
        for line in text.split("\n")[:6]:
            print(f"  {line[:150]}")
        if len(text.split("\n")) > 6:
            print(f"  ... и ещё {len(text.split('\n')) - 6} строк")
    else:
        print("  (пусто)")
    print()


# ─── Команды ────────────────────────────────────────────────────────────

def cmd_stats():
    """Статистика БД."""
    conn = open_db()
    print(f"📊 Статистика: {SQLITE_PATH}\n")
    for tbl in ["sessions", "messages", "memories", "memories_fts",
                 "chunks", "vec_chunks", "worker_state", "embedding_errors"]:
        try:
            cur = conn.execute(f"SELECT COUNT(*) FROM {tbl}")
            print(f"  {tbl}: {cur.fetchone()[0]}")
        except Exception as e:
            print(f"  {tbl}: {e}")

    # Диапазон дат
    try:
        cur = conn.execute("SELECT MIN(timestamp), MAX(timestamp) FROM memories")
        mn, mx = cur.fetchone()
        print(f"\n  Диапазон memories: {fmt_ts(mn)} → {fmt_ts(mx)}")
    except Exception:
        pass

    # По ролям
    try:
        cur = conn.execute("SELECT role, COUNT(*) as cnt FROM memories GROUP BY role ORDER BY cnt DESC")
        print("\n  По ролям:")
        for r in cur.fetchall():
            print(f"    {r['role']}: {r['cnt']}")
    except Exception:
        pass

    conn.close()


def cmd_fts(query: str, limit: int = 10):
    """Полнотекстовый поиск через FTS5."""
    conn = open_db()
    q = query.strip()
    if not q:
        print("❌ Пустой запрос")
        conn.close()
        return

    print(f"🔍 FTS5 поиск: «{q}» (limit={limit})\n")

    # Пробуем FTS5
    cur = conn.execute("""
        SELECT m.id, m.session_key, m.seq, m.role, m.content, m.timestamp, m.extra
        FROM memories_fts f
        JOIN memories m ON m.id = f.rowid
        WHERE memories_fts MATCH ?
        ORDER BY rank
        LIMIT ?
    """, (q, limit))
    rows = cur.fetchall()

    if rows:
        print(f"Найдено: {len(rows)}\n")
        for r in rows:
            print_memory(r)
    else:
        # Fallback: LIKE
        print("  FTS5 пуст — пробую LIKE...\n")
        cur = conn.execute("""
            SELECT id, session_key, seq, role, content, timestamp, extra
            FROM memories
            WHERE content LIKE ? ESCAPE '\\'
            ORDER BY id DESC
            LIMIT ?
        """, (f"%{q}%", limit))
        rows = cur.fetchall()
        if rows:
            print(f"Найдено (LIKE): {len(rows)}\n")
            for r in rows:
                print_memory(r)
        else:
            print("  (ничего не найдено)")

    conn.close()


def cmd_vec(query: str, limit: int = 5):
    """Векторный поиск через sqlite-vec."""
    conn = open_db()
    if not load_vec(conn):
        print("❌ sqlite-vec не загружен")
        conn.close()
        return

    q = query.strip()
    if not q:
        print("❌ Пустой запрос")
        conn.close()
        return

    print(f"🧠 Векторный поиск: «{q}» (limit={limit})\n")

    # Получаем эмбеддинг запроса
    vec = embed_text(q)
    if vec is None:
        print("  ⚠️  bge-m3 не доступен. Пробую FTS fallback...")
        conn.close()
        cmd_fts(query, limit)
        return

    blob = vec_to_blob(vec)

    # Ищем в vec_chunks
    cur = conn.execute("""
        SELECT v.rowid, v.distance, c.id, c.session_key, c.message_id_from,
               c.message_id_to, c.kind, c.lang, c.content, c.ts_from
        FROM vec_chunks v
        JOIN chunks c ON c.id = v.rowid
        WHERE v.embedding MATCH ?
        AND k = ?
    """, (blob, limit))
    rows = cur.fetchall()

    if rows:
        print(f"Найдено: {len(rows)}\n")
        for r in rows:
            print_chunk(r)
    else:
        print("  (ничего не найдено)")

    conn.close()


def cmd_similar(chunk_id: int, limit: int = 5):
    """Поиск похожих чанков по id."""
    conn = open_db()
    if not load_vec(conn):
        print("❌ sqlite-vec не загружен")
        conn.close()
        return

    # Проверяем, есть ли такой чанк
    cur = conn.execute("SELECT id, content, kind FROM chunks WHERE id = ?", (chunk_id,))
    src = cur.fetchone()
    if not src:
        print(f"❌ Чанк #{chunk_id} не найден")
        conn.close()
        return

    print(f"🔍 Похожие на чанк #{chunk_id}:")
    print(f"   {src['content'][:150] if src['content'] else '(пусто)'}...\n")

    cur = conn.execute("""
        SELECT v.rowid, v.distance, c.id, c.kind, c.lang, c.content, c.ts_from
        FROM vec_chunks v
        JOIN chunks c ON c.id = v.rowid
        WHERE v.embedding MATCH (SELECT embedding FROM vec_chunks WHERE rowid = ?)
        AND v.rowid != ?
        AND k = ?
    """, (chunk_id, chunk_id, limit))
    rows = cur.fetchall()

    if rows:
        print(f"Найдено: {len(rows)}\n")
        for r in rows:
            print_chunk(r)
    else:
        print("  (нет похожих)")

    conn.close()


# ─── CLI ───────────────────────────────────────────────────────────────
def main():
    ap = argparse.ArgumentParser(description="Поиск по SQLite БД nanobot 0.4")
    ap.add_argument("command", choices=["fts", "vec", "stats", "similar"],
                    help="Команда: fts (текст), vec (вектор), stats, similar (по id)")
    ap.add_argument("query", nargs="?", default="", help="Поисковый запрос")
    ap.add_argument("--limit", type=int, default=10, help="Количество результатов (по умолч. 10)")
    ap.add_argument("--sqlite-path", default="", help="Путь к SQLite БД (или SQLITE_PATH env)")
    args = ap.parse_args()

    global SQLITE_PATH
    SQLITE_PATH = resolve_sqlite_path(args.sqlite_path)
    if not SQLITE_PATH:
        print("❌ SQLITE_PATH не указан и база не найдена", file=sys.stderr)
        sys.exit(1)

    if args.command == "stats":
        cmd_stats()
    elif args.command == "fts":
        if not args.query:
            print("❌ Укажите запрос: search-sqlite.py fts \"текст\"")
            sys.exit(1)
        cmd_fts(args.query, args.limit)
    elif args.command == "vec":
        if not args.query:
            print("❌ Укажите запрос: search-sqlite.py vec \"текст\"")
            sys.exit(1)
        cmd_vec(args.query, args.limit)
    elif args.command == "similar":
        try:
            chunk_id = int(args.query)
        except (ValueError, TypeError):
            print("❌ Укажите числовой id чанка: search-sqlite.py similar 12345")
            sys.exit(1)
        cmd_similar(chunk_id, args.limit)


if __name__ == "__main__":
    main()
