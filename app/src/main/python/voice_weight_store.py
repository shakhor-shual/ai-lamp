"""Install data-only voice weights from the project's GitHub Releases."""
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import threading
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener, Request

from reaction_prototype import LANGUAGE_PROFILES, SUPPORTED_LANGUAGES, WEIGHTS_FORMAT, load_weights, primary_language

_REPOSITORY = "shakhor-shual/ai-lamp"
CATALOG_URL = f"https://raw.githubusercontent.com/{_REPOSITORY}/master/voice-weights/catalog.json"
_RELEASE_BASE = f"https://github.com/{_REPOSITORY}/releases/download"
_MAX_PACKAGE = 8 * 1024 * 1024
_MAX_CATALOG = 128 * 1024
_INSTALL_LOCK = threading.Lock()


class _GitHubRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        url = urlsplit(newurl)
        if url.scheme != "https" or url.netloc not in {
            "github.com", "raw.githubusercontent.com", "release-assets.githubusercontent.com",
            "objects.githubusercontent.com",
        }:
            raise ValueError("Unexpected GitHub redirect")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def _open(url):
    return build_opener(_GitHubRedirect()).open(
        Request(url, headers={"User-Agent": "AI-Lamp-Voice-Weights"}), timeout=12
    )


def _entry(catalog, language):
    if not isinstance(catalog, dict) or catalog.get("schemaVersion") != 1:
        raise ValueError("Unsupported voice catalog")
    entries = catalog.get("packages")
    if not isinstance(entries, list):
        raise ValueError("Invalid voice catalog")
    candidates = []
    for item in entries:
        if not isinstance(item, dict):
            raise ValueError("Invalid voice package")
        if (item.get("language") != language or item.get("format") != WEIGHTS_FORMAT
                or item.get("runtimeProfile") != LANGUAGE_PROFILES.get(language)):
            continue
        if (type(item.get("version")) is not int or item["version"] < 1
                or type(item.get("sizeBytes")) is not int or not 1 <= item["sizeBytes"] <= _MAX_PACKAGE
                or not re.fullmatch(r"[a-f0-9]{64}", str(item.get("sha256")))
                or not re.fullmatch(r"voice-weights-v[0-9]+", str(item.get("release")))
                or not re.fullmatch(r"[a-z0-9][a-z0-9._-]{0,90}\.json\.gz", str(item.get("asset")))):
            raise ValueError("Invalid voice package")
        candidates.append(item)
    return max(candidates, key=lambda x: x["version"], default=None)


def _current(root, lang):
    try:
        entry = json.loads((root / f"{lang}.json").read_text(encoding="utf-8"))
        digest = entry["sha256"]
        if (entry.get("format") != WEIGHTS_FORMAT
                or entry.get("runtimeProfile") != LANGUAGE_PROFILES.get(lang)
                or entry.get("language") != lang
                or not re.fullmatch(r"[a-f0-9]{64}", digest)
                or type(entry["version"]) is not int or entry["version"] < 1):
            return None
        path = root / f"{lang}-{digest}.json.gz"
        if path.is_file() and path.stat().st_size == entry["sizeBytes"]:
            return entry, path
    except (OSError, ValueError, TypeError, KeyError):
        return None
    return None


def installed_path(directory, language):
    if directory is None:
        return None
    current = _current(Path(directory), primary_language(language))
    return current[1] if current else None


def _install(root, lang, package):
    current = _current(root, lang)
    version = package["version"]
    if current and current[0]["version"] >= version:
        return {"status": "current", "language": lang, "version": current[0]["version"]}
    root.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256()
    size = 0
    release = f"{_RELEASE_BASE}/{package['release']}/{package['asset']}"
    with tempfile.TemporaryDirectory(dir=root) as staging:
        candidate = Path(staging) / "weights.json.gz"
        with _open(release) as response, candidate.open("wb") as file:
            while chunk := response.read(64 * 1024):
                size += len(chunk)
                if size > package["sizeBytes"]:
                    raise ValueError("Voice weights exceed declared size")
                digest.update(chunk)
                file.write(chunk)
        if size != package["sizeBytes"] or digest.hexdigest() != package["sha256"]:
            raise ValueError("Voice weights checksum or size mismatch")
        load_weights(candidate, expected_language=lang)
        destination = root / f"{lang}-{package['sha256']}.json.gz"
        os.replace(candidate, destination)
        pointer = Path(staging) / "active.json"
        pointer.write_text(json.dumps(package), encoding="utf-8")
        os.replace(pointer, root / f"{lang}.json")
    return {"status": "installed", "language": lang, "version": version}


def install(directory, language):
    lang = primary_language(language)
    if lang not in SUPPORTED_LANGUAGES:
        return {"status": "unsupported", "language": lang}
    with _open(CATALOG_URL) as response:
        raw = response.read(_MAX_CATALOG + 1)
    if len(raw) > _MAX_CATALOG:
        raise ValueError("Voice catalog exceeds size limit")
    package = _entry(json.loads(raw), lang)
    if package is None:
        return {"status": "unavailable", "language": lang}
    with _INSTALL_LOCK:
        return _install(Path(directory), lang, package)


def install_json(directory, language):
    return json.dumps(install(directory, language))
