"""Install optional voice language packs without using the voice request thread."""
import hashlib
import json
from pathlib import Path
import re
import tempfile
import threading
from urllib.error import HTTPError

from reaction_language_pack import READY_PACK_FORMAT, install_style, prepare_language_pack
from reaction_prototype import LANGUAGE_PROFILES, primary_language
from voice_weight_store import _open

_BASE = "https://raw.githubusercontent.com/shakhor-shual/ai-lamp/master/voice-language-packs"
_MAX_CATALOG = 128 * 1024
_MAX_PACK = 4 * 1024 * 1024
_LOCK = threading.Lock()


def _catalog():
    with _open(f"{_BASE}/catalog.json") as response:
        raw = response.read(_MAX_CATALOG + 1)
    if len(raw) > _MAX_CATALOG:
        raise ValueError("voice language pack catalog is too large")
    catalog = json.loads(raw)
    if catalog.get("schemaVersion") != 1 or not isinstance(catalog.get("packages"), list):
        raise ValueError("unsupported voice language pack catalog")
    return catalog["packages"]


def _catalog_entry(packages, language):
    entries = []
    for item in packages:
        if (item.get("language") != language
                or item.get("runtimeProfile") != LANGUAGE_PROFILES[language]
                or item.get("format") != READY_PACK_FORMAT):
            continue
        if (type(item.get("version")) is not int or item["version"] < 1
                or type(item.get("sizeBytes")) is not int or not 1 <= item["sizeBytes"] <= _MAX_PACK
                or not re.fullmatch(r"[a-f0-9]{64}", str(item.get("sha256")))
                or not re.fullmatch(rf"{language}/[a-z0-9-]+\.zip", str(item.get("path")))):
            raise ValueError("invalid voice language pack entry")
        entries.append(item)
    return max(entries, key=lambda item: item["version"], default=None)


def _active(root, language):
    try:
        data = json.loads((root / f"{language}.json").read_text(encoding="utf-8"))
        digest, weight = data["sha256"], data["weights"]
        if (not re.fullmatch(r"[a-f0-9]{64}", digest)
                or not re.fullmatch(rf"{language}-[a-f0-9]{{64}}\.json\.gz", weight)
                or type(data["version"]) is not int):
            return None
        pack = root / digest
        paths = pack / "bundle.zip", pack / "rules.json", root / "models" / weight
        if all(path.is_file() for path in paths):
            return data, paths
    except (OSError, KeyError, ValueError, TypeError):
        pass
    return None


def installed_model(directory, language):
    if directory is not None:
        current = _active(Path(directory), primary_language(language))
        if current:
            _, (_, rules, weights) = current
            return weights, rules
    return None


def enabled_for(workspace, language):
    return (Path(workspace) / f".voice-pack-{language}").is_file()


def install(directory, workspace, language, gender):
    language = primary_language(language)
    if language not in LANGUAGE_PROFILES:
        return "unavailable"
    if gender not in {"female", "male"}:
        return "choose_gender"
    root = Path(directory)
    workspace = Path(workspace)
    try:
        entry = _catalog_entry(_catalog(), language)
    except HTTPError as exc:
        if exc.code != 404:
            raise
        entry = None
    with _LOCK:
        current = _active(root, language)
        if current and not _is_new(entry, current):
            entry, (source, _, _) = current
            style_added = _prepare_style(source, root, workspace, language, gender)
            already_enabled = enabled_for(workspace, language)
            (workspace / f".voice-pack-{language}").touch()
            return "current" if already_enabled and not style_added else "style_installed"
        if entry is None:
            return "unavailable"
        _install_ready(root, language, entry, workspace=workspace, gender=gender)
        return "installed"


def _is_new(entry, current):
    return entry is not None and (current is None or (
        entry["version"] >= current[0]["version"] and entry["sha256"] != current[0]["sha256"]
    ))


def update_installed(directory):
    root = Path(directory)
    if not any(_active(root, language) for language in LANGUAGE_PROFILES):
        return
    packages = _catalog()
    with _LOCK:
        for language in LANGUAGE_PROFILES:
            current = _active(root, language)
            entry = _catalog_entry(packages, language)
            if current and _is_new(entry, current):
                _install_ready(root, language, entry)


def _install_ready(root, language, entry, *, workspace=None, gender="female"):
    root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root) as staging:
        stage = Path(staging)
        source = stage / "bundle.zip"
        with _open(f"{_BASE}/{entry['path']}") as response:
            data = response.read(entry["sizeBytes"] + 1)
        if len(data) != entry["sizeBytes"] or hashlib.sha256(data).hexdigest() != entry["sha256"]:
            raise ValueError("voice language pack checksum or size mismatch")
        source.write_bytes(data)
        _, style, rules, weights = prepare_language_pack(
            source, root / "models", language=language, gender=gender, require_ready=True,
        )
        (stage / "rules.json").write_text(rules, encoding="utf-8")
        pointer = stage / "active.json"
        pointer.write_text(json.dumps({**entry, "weights": weights.name}), encoding="utf-8")
        destination = root / entry["sha256"]
        destination.mkdir(exist_ok=True)
        source.replace(destination / "bundle.zip")
        (stage / "rules.json").replace(destination / "rules.json")
        if workspace is not None:
            _install_style(workspace, style)
            (workspace / f".voice-pack-{language}").touch()
        pointer.replace(root / f"{language}.json")


def _prepare_style(source, root, workspace, language, gender):
    _, style, _, _ = prepare_language_pack(source, root / "models", language=language, gender=gender)
    return _install_style(workspace, style)


def _install_style(workspace, style):
    target = workspace / "MyStyle.json"
    if target.exists() or target.is_symlink():
        return False
    workspace.mkdir(parents=True, exist_ok=True)
    try:
        install_style(workspace, style)
    except ValueError:
        if not target.exists():
            raise
        return False
    return True
