"""Проверка и установка переносимого архива агента."""
import hashlib
import json
import os
import shutil
import sqlite3
import stat
from contextlib import closing
from pathlib import Path, PurePosixPath
from uuid import uuid4
from zipfile import ZipFile

from agent_export import WEBUI_BACKGROUND_FILES
from remote_credentials import FILENAME as REMOTE_CREDENTIALS

REQUIRED = {"sessions.sqlite3", "config.json", "alamp_config.json"}
WORKSPACE_DIRS = ("prompts", "skills", "memory")


def _allowed(name: str) -> bool:
    path = PurePosixPath(name)
    if path.as_posix() != name or "\\" in name or ".." in path.parts:
        return False
    if name in REQUIRED or name == REMOTE_CREDENTIALS or name in WEBUI_BACKGROUND_FILES:
        return True
    if len(path.parts) < 2 or path.parts[0] != "workspace":
        return False
    if len(path.parts) == 2:
        return path.suffix == ".md" or path.name == "MyStyle.json"
    return path.parts[1] in WORKSPACE_DIRS and ".git" not in path.parts


def unpack_archive(archive: Path, stage: Path, *, only=None) -> None:
    with ZipFile(archive) as bundle:
        entries = bundle.infolist()
        names = {entry.filename for entry in entries}
        if len(names) != len(entries) or "manifest.json" not in names:
            raise ValueError("ZIP содержит дубликаты или отсутствует манифест")
        if bundle.getinfo("manifest.json").file_size > 8 * 1024 * 1024:
            raise ValueError("Манифест слишком большой")
        manifest = json.loads(bundle.read("manifest.json"))
        if manifest.get("format") != "alamp-agent" or manifest.get("version") != 1:
            raise ValueError("Версия архива не поддерживается")
        files = manifest["files"]
        if not isinstance(files, dict) or names != set(files) | {"manifest.json"} or not REQUIRED <= files.keys():
            raise ValueError("Состав ZIP не совпадает с манифестом")
        selected = set(files) if only is None else set(only)
        if not selected <= files.keys():
            raise ValueError("В ZIP нет требуемых файлов")
        if sum(bundle.getinfo(name).file_size for name in selected) > shutil.disk_usage(stage).free:
            raise OSError("Недостаточно места для распаковки")
        for name, expected in files.items():
            entry = bundle.getinfo(name)
            if not _allowed(name) or entry.is_dir() or stat.S_ISLNK(entry.external_attr >> 16):
                raise ValueError("Недопустимый путь в ZIP")
            if entry.file_size != expected["size"]:
                raise ValueError("Размер файла не совпадает с манифестом")
            if name == "webui/background-style" and entry.file_size > 4096:
                raise ValueError("Файл настроек фона слишком большой")
            if name == "webui/background.png" and entry.file_size > 128 * 1024 * 1024:
                raise ValueError("Файл фона слишком большой")
            if name not in selected:
                continue
            destination = stage / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            digest = hashlib.sha256()
            with bundle.open(entry) as source, destination.open("xb") as target:
                for block in iter(lambda: source.read(1024 * 1024), b""):
                    digest.update(block)
                    target.write(block)
            if digest.hexdigest() != expected["sha256"]:
                raise ValueError("Контрольная сумма файла не совпадает с манифестом")
            if name == "webui/background.png":
                from PIL import Image

                with Image.open(destination, formats=("PNG",)) as image:
                    if image.width * image.height > 32_000_000 or getattr(image, "n_frames", 1) != 1:
                        raise ValueError("В архиве недопустимое изображение фона")
                    image.verify()


def validate_database(
    path: Path, max_version: int, vec_extension: str | None, *, normalize_journal: bool = True,
) -> None:
    with closing(sqlite3.connect(path, isolation_level=None)) as db:
        version, = db.execute("PRAGMA user_version").fetchone()
        if not 1 <= version <= max_version:
            raise ValueError("Версия базы не поддерживается")
        has_vectors = db.execute("SELECT 1 FROM sqlite_master WHERE name='vec_chunks'").fetchone()
        if has_vectors:
            if not vec_extension:
                raise ValueError("Для этой базы требуется sqlite-vec")
            db.enable_load_extension(True)
            try:
                db.load_extension(vec_extension)
            finally:
                db.enable_load_extension(False)
        if db.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise ValueError("SQLite обнаружила повреждение базы")
        db.execute("PRAGMA foreign_keys=ON")
        key = "websocket:" + str(uuid4())
        db.execute("BEGIN")
        try:
            db.execute("""INSERT INTO sessions
                (key, created_at, updated_at, metadata, last_archived, revision, generation, title, preview)
                VALUES (?, '', '', '{}', 0, 0, ?, '', '')""", (key, str(uuid4())))
            db.execute("""INSERT INTO messages (session_key, position, record) VALUES (?, 0, ?)
                ON CONFLICT(session_key, position) DO UPDATE SET record=excluded.record
                WHERE messages.record != excluded.record""",
                (key, '{"role":"user","content":"AI-Lamp import check","timestamp":"2026-01-01T00:00:00Z"}'))
        finally:
            db.rollback()
        if normalize_journal:
            db.execute("PRAGMA journal_mode=DELETE")


def retarget_session_workspaces(database: Path, workspace: Path, source_paths) -> int:
    """Переносит привязки диалогов к известному исходному workspace."""
    if not database.is_file():
        return 0
    destination = str(workspace)
    sources = {str(path).rstrip("/") for path in source_paths if path} - {destination}
    if not sources:
        return 0

    updated = 0
    with closing(sqlite3.connect(database)) as db, db:
        if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='sessions'").fetchone():
            return 0
        for old in sources:
            cursor = db.execute("""
                UPDATE sessions
                SET metadata = json_set(metadata, '$.workspace_scope.project_path', ?)
                WHERE json_valid(metadata)
                  AND COALESCE(
                      NULLIF(json_extract(metadata, '$.workspace_scope.project_path'), ''),
                      json_extract(metadata, '$.workspace_scope.path')
                  ) = ?
            """, (destination, old))
            updated += cursor.rowcount
    return updated


def replace_agent(stage: Path, workspace: Path, database: Path, config: Path, embeddings: Path, credentials_store: Path | None = None) -> None:
    """Заменяет только переносимые данные и возвращает старые файлы при ошибке записи."""
    incoming = stage / "workspace"
    markdown = {file.name for file in workspace.glob("*.md") if file.is_file() or file.is_symlink()}
    markdown.update(file.name for file in incoming.glob("*.md"))
    moves = [(incoming / name, workspace / name) for name in (*sorted(markdown), *WORKSPACE_DIRS)]
    moves.append((incoming / "MyStyle.json", workspace / "MyStyle.json"))
    if any((stage / name).is_file() for name in WEBUI_BACKGROUND_FILES):
        if (config.parent / "webui").is_symlink():
            raise ValueError("Каталог оформления WebUI указывает за пределы профиля")
        moves.extend((stage / name, config.parent / name) for name in WEBUI_BACKGROUND_FILES)
    moves.extend([(stage / "config.json", config), (stage / "alamp_config.json", embeddings)])
    moves.extend((None, target.with_name(target.name + ".bak")) for target in (config, embeddings))
    moves.extend((None, Path(str(database) + suffix)) for suffix in ("-wal", "-shm", "-journal"))
    moves.append((stage / "sessions.sqlite3", database))
    if credentials_store is not None:
        moves.append((stage / REMOTE_CREDENTIALS, credentials_store))
    install_files(stage, moves)


def install_files(stage: Path, moves, after_install=None) -> None:
    """Apply file replacements with rollback if the operation fails."""
    rollback = stage / "previous"
    rollback.mkdir()
    saved = []
    installed = []
    created = []
    try:
        for index, (source, target) in enumerate(moves):
            if target.exists() or target.is_symlink():
                previous = rollback / str(index)
                os.replace(target, previous)
                saved.append((previous, target))
            if source is not None and source.exists():
                missing = []
                parent = target.parent
                while not parent.exists():
                    missing.append(parent)
                    parent = parent.parent
                for folder in reversed(missing):
                    folder.mkdir()
                    created.append(folder)
                os.replace(source, target)
                installed.append((target, source))
        if after_install is not None:
            after_install()
    except Exception:
        for target, source in reversed(installed):
            os.replace(target, source)
        for folder in reversed(created):
            folder.rmdir()
        for previous, target in reversed(saved):
            os.replace(previous, target)
        raise
