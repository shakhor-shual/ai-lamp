#!/usr/bin/env python3
"""Build a resumable vector index in a separate copy of a memory database."""

import argparse
import asyncio
import fcntl
import json
import logging
import os
import sqlite3
import sys
import tempfile
from contextlib import closing
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "app/src/main/python"))

from alamp_memory import vectorize
from alamp_memory.config import load_services


def prepare(source, target, signature):
    with tempfile.TemporaryDirectory(dir=target.parent) as directory:
        staged = Path(directory) / "sessions.sqlite3"
        staged.touch(mode=0o600)
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as original:
            with closing(sqlite3.connect(staged)) as db:
                original.backup(db)
                db.execute("PRAGMA journal_mode=DELETE")
                if not vectorize._load_vec(db):
                    raise RuntimeError("sqlite-vec is unavailable")
                with db:
                    db.execute("DELETE FROM vec_chunks")
                    db.execute("DELETE FROM chunks")
                    db.execute("DELETE FROM embedding_errors")
                    vectorize.set_state(db, 0, {})
                    db.execute("DROP TABLE IF EXISTS alamp_reindex_job")
                    db.execute("CREATE TABLE alamp_reindex_job (signature TEXT NOT NULL)")
                    db.execute("INSERT INTO alamp_reindex_job VALUES (?)", (signature,))
        os.link(staged, target)


async def run(target, signature, pages):
    with closing(sqlite3.connect(target.as_uri() + "?mode=rw", uri=True)) as db:
        if db.execute("SELECT signature FROM alamp_reindex_job").fetchone() != (signature,):
            raise RuntimeError("Source, embedder or chunking settings differ from the staged job")
        position, _ = vectorize.get_state(db)
        maximum = db.execute("SELECT COALESCE(MAX(id), 0) FROM memories").fetchone()[0]
        processed_pages = 0
        while position < maximum and (pages is None or processed_pages < pages):
            position, stats = await vectorize.vectorize_once(db, position, str(target), max_id=maximum)
            processed_pages += 1
            logging.info("checkpoint=%d/%d %s", position, maximum, stats)
        complete = position >= maximum
        chunks, vectors, missing_vector, orphan_vector, invalid_source = db.execute("""
            SELECT (SELECT count(*) FROM chunks), (SELECT count(*) FROM vec_chunks_rowids),
                   EXISTS(SELECT 1 FROM chunks c WHERE NOT EXISTS(
                       SELECT 1 FROM vec_chunks_rowids v WHERE v.rowid=c.id)),
                   EXISTS(SELECT 1 FROM vec_chunks_rowids v WHERE NOT EXISTS(
                       SELECT 1 FROM chunks c WHERE c.id=v.rowid)),
                   EXISTS(SELECT 1 FROM chunks c
                       LEFT JOIN memories a ON a.id=c.message_id_from AND a.session_key=c.session_key
                       LEFT JOIN memories b ON b.id=c.message_id_to AND b.session_key=c.session_key
                       WHERE a.id IS NULL OR b.id IS NULL)
        """).fetchone()
        if missing_vector or orphan_vector or invalid_source:
            raise RuntimeError("Chunk references failed verification")
        logging.info("%s: checkpoint=%d/%d, chunks=%d, vectors=%d",
                     "complete" if complete else "paused", position, maximum, chunks, vectors)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("target", type=Path)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--pages", type=int, help="Stop after this many pages. Omit to finish.")
    args = parser.parse_args()
    if args.pages is not None and args.pages < 1:
        parser.error("--pages must be positive")
    source, target = args.source.resolve(), args.target.resolve()
    if not source.is_file() or source == target or (target.exists() and source.samefile(target)):
        parser.error("Provide an existing source and a separate destination")
    os.environ["ALAMP_CONFIG_PATH"] = str(args.config.resolve(strict=True))
    os.environ.setdefault("SQLITE_VEC_SO_PATH", str(ROOT / "app/data/vec0.so"))
    services = load_services(str(target))
    if len(services) != 1 or not services[0].get("indexing", True) or services[0].get("model") != vectorize.MODEL:
        parser.error(f"--config must specify exactly one indexing service using {vectorize.MODEL}")
    signature = json.dumps([str(source), services[0]["url"], vectorize.MODEL,
                            vectorize.RULES_VERSION, vectorize.OVERLAP, vectorize.READ_CHUNK])
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    with target.with_suffix(target.suffix + ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if not target.exists():
            prepare(source, target, signature)
        asyncio.run(run(target, signature, args.pages))


if __name__ == "__main__":
    main()
