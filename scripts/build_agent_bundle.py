#!/usr/bin/env python3
"""Собирает ZIP для импорта ассистента в AI-Lamp из папки профиля."""

import argparse
import json
import sqlite3
import sys
from contextlib import closing
from pathlib import Path
from tempfile import NamedTemporaryFile, TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))

from agent_export import snapshot_agent, write_archive
from android_profile_config import normalize_android_profile


def input_file(profile: Path, *names: str) -> Path:
    for name in names:
        candidate = profile / name
        if candidate.is_file():
            return candidate
    raise FileNotFoundError(f"В {profile} нужен файл {' или '.join(names)}")


def build_bundle(
    profile: Path, output: Path, database: Path | None = None, *,
    config: Path | None = None, android_local: bool = False,
) -> None:
    if database is None:
        database = input_file(profile, "sessions.sqlite3", "sessions_template.sqlite3")
    if config is None:
        config = input_file(profile, "config.json", "tpl_config.json")
    embeddings = input_file(profile, "alamp_config.json")

    with TemporaryDirectory(prefix="ailamp-agent-") as directory:
        snapshot = Path(directory)
        snapshot_agent(snapshot, profile, database, config, embeddings)
        for name in ("config.json", "alamp_config.json"):
            path = snapshot / name
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (UnicodeError, json.JSONDecodeError) as error:
                raise ValueError(f"{name}: некорректный JSON") from error
            if not isinstance(data, dict):
                raise ValueError(f"{name}: ожидается JSON-объект")
            if name == "config.json" and android_local:
                normalize_android_profile(data, local_copy=True)
                path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        # The reindex job signature describes the local source and embedder.
        with closing(sqlite3.connect(snapshot / "sessions.sqlite3")) as copied_db, copied_db:
            copied_db.execute("DROP TABLE IF EXISTS alamp_reindex_job")

        # Publish only a completed archive, with private permissions and no overwrite.
        with NamedTemporaryFile(dir=output.parent, prefix=".ailamp-agent-") as archive:
            write_archive(snapshot, archive)
            archive.flush()
            output.hardlink_to(archive.name)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", type=Path, help="Папка с базой, конфигами и промптами ассистента")
    parser.add_argument("--database", type=Path, help="Взять указанную SQLite-базу для архива")
    parser.add_argument("--config", type=Path, help="Взять указанную конфигурацию вместо config.json профиля")
    parser.add_argument(
        "--android-local", action="store_true",
        help="Локальный профиль Android с подключением к WebView и выключенными Telegram, Matrix и почтой",
    )
    parser.add_argument(
        "-o", "--output", type=Path,
        help="Путь к новому ZIP (по умолчанию в папке профиля: alamp-agent-<папка>.zip)",
    )
    args = parser.parse_args()
    profile = args.profile.resolve()
    output = args.output or profile / f"alamp-agent-{profile.name}.zip"
    if output.exists() or output.is_symlink():
        parser.exit(1, f"Архив уже существует: {output}\n")

    try:
        database = args.database.resolve(strict=True) if args.database is not None else None
        config = args.config.resolve(strict=True) if args.config is not None else None
        build_bundle(profile, output, database, config=config, android_local=args.android_local)
    except (OSError, ValueError, sqlite3.Error) as error:
        parser.exit(1, f"Ошибка сборки: {error}\n")
    print(output.absolute())


if __name__ == "__main__":
    main()
