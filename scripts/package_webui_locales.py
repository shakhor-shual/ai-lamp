"""Build the AI-Lamp NanoBot wheel from the vendored upstream ARM64 wheel."""

import argparse
import base64
import csv
import gzip
import hashlib
import io
import json
import re
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

DIST = "nanobot/web/dist/"
LABELS = {"de": "Deutsch", "el": "Ελληνικά", "pl": "Polski", "ru": "Русский"}
BOOT_COPY = {
    "de": {"boot": "NanoBot wird geladen…", "description": "NanoBot-Weboberfläche für Ihren Arbeitsbereich."},
    "el": {"boot": "Φόρτωση του NanoBot…", "description": "Διεπαφή ιστού NanoBot για τον χώρο εργασίας σας."},
    "pl": {"boot": "Wczytywanie NanoBot…", "description": "Interfejs webowy NanoBot dla Twojego obszaru roboczego."},
    "ru": {"boot": "Загрузка NanoBot…", "description": "Веб-интерфейс NanoBot для вашего рабочего пространства."},
}
LOADER = re.compile(
    r'"(?P<key>[^"]+/locales/en(?:\.json|/common\.json))":'
    r'\(\)=>[\w$]+\(\(\)=>import\("\./locale-en-[\w-]+\.js"\)'
    r'\.then\(e=>e\.(?P<namespace>[\w$]+)\),\[\]\)'
)


def dump(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def locale_entry(source, catalogs, filenames):
    """Extend NanoBot's existing locale registry and lazy imports."""
    registry = re.search(r'("nanobot\.locale",[\w$]+=\[)([^]]+)(\])', source)
    if not registry:
        raise ValueError("NanoBot locale registry not found")
    labels = "".join(f',{{code:{dump(code)},nativeLabel:{dump(label)}}}' for code, label in LABELS.items())
    source = source[:registry.end(2)] + labels + source[registry.end(2):]
    namespaces = set()

    def register(match):
        namespace = match["namespace"]
        namespaces.add(namespace)
        entries = [match[0]]
        for code, filename in filenames.items():
            key = re.sub(r"/locales/en(?=[./])", f"/locales/{code}", match["key"])
            entries.append(f'{dump(key)}:()=>import("./{filename}").then(e=>e.{namespace})')
        return ",".join(entries)

    source = LOADER.sub(register, source)
    if not namespaces or any(namespaces != set(catalog) for catalog in catalogs.values()):
        raise ValueError("NanoBot locale modules do not match the bundled catalog namespaces")
    setters = list(re.finditer(
        r"async function ([\w$]+)\(([\w$]+)\)\{await [\w$]+\(\),"
        r"await [\w$]+\(\2\),await [\w$]+\.changeLanguage\(\2\)(?:,[\w$]+\(\2\))?\}",
        source,
    ))
    if len(setters) != 1:
        raise ValueError("NanoBot WebUI language setter not found uniquely")
    setter = setters[0]
    bridge = (
        f";window.aiLampSetWebUiLanguage=locale=>{setter[1]}(locale)"
        '.catch(error=>console.warn("AI-Lamp: WebUI language change failed",error));'
        "if(window.aiLampPendingWebUiLanguage){"
        "window.aiLampSetWebUiLanguage(window.aiLampPendingWebUiLanguage);"
        "delete window.aiLampPendingWebUiLanguage;}"
    )
    source = source[:setter.end()] + bridge + source[setter.end():]
    return source


def digest(contents):
    return hashlib.sha256(contents).hexdigest()


def localize(entries, catalogs):
    manifest_path = DIST + "asset-manifest.json"
    manifest = json.loads(entries[manifest_path])
    entry = DIST + manifest["index.html"]["file"]
    modules = {
        code: "\n".join(f"export const {namespace}={{default:{dump(values)}}};"
                        for namespace, values in catalog.items()).encode()
        for code, catalog in catalogs.items()
    }
    filenames = {code: f"locale-{code}-{digest(module)[:12]}.js" for code, module in modules.items()}
    entries[entry] = locale_entry(entries[entry].decode(), catalogs, filenames).encode()

    index_path = DIST + "index.html"
    index = entries[index_path].decode()
    boot_copy = "".join(f"          {code}: {dump(copy)},\n" for code, copy in BOOT_COPY.items())
    marker = "        var copy = {\n"
    if index.count(marker) != 1:
        raise ValueError("NanoBot boot locale dictionary not found")
    entries[index_path] = index.replace(marker, marker + boot_copy).encode()
    revision = digest(entries[index_path] + entries[entry])[:12]
    asset_dir = f"assets-ailamp-{revision}"

    for code, filename in filenames.items():
        path = f"assets/{filename}"
        manifest[f"./locales/{code}/common.json"] = {"file": path, "isDynamicEntry": True}
        entries[DIST + path] = modules[code]
        entries[DIST + path + ".gz"] = gzip.compress(modules[code], mtime=0)
    entries[manifest_path] = dump(manifest).encode()

    # The original chunks are cached as immutable. Give this bundle its own
    # asset path so an upgraded device receives a consistent module graph.
    relocated = {}
    for name, contents in entries.items():
        if name.startswith(DIST):
            base = name.removesuffix(".gz")
            if base.endswith((".js", ".html", ".css", "asset-manifest.json")):
                raw = entries[base]
                updated = raw.replace(b"assets/", f"{asset_dir}/".encode())
                if name.endswith(".gz"):
                    contents = gzip.compress(updated, mtime=0) if gzip.decompress(contents) != updated else contents
                else:
                    contents = updated
            name = name.replace(DIST + "assets/", DIST + asset_dir + "/", 1)
        relocated[name] = contents
    return relocated


def route_updates_through_ai_lamp(entries):
    path = "nanobot/webui/settings_routes.py"
    source = entries[path].decode()
    marker = '        if action.startswith("update-") and self._runtime_surface == "native":'
    if source.count(marker) != 1:
        raise ValueError("NanoBot updater dispatch guard not found uniquely")
    guard = (
        '        if os.environ.get("ALAMP_MANAGED_UPDATES") == "1" and (\n'
        '            action.startswith("update-") or action == "version-check"\n'
        '        ):\n'
        '            return SettingsRouteResult.failure(409, "Update this installation through AI-Lamp.")\n'
    )
    if "\nimport os\n" not in source:
        source = source.replace("from __future__ import annotations\n",
                                "from __future__ import annotations\n\nimport os\n", 1)
    entries[path] = source.replace(marker, guard + marker, 1).encode()


def pack(source, target, catalogs):
    with ZipFile(source) as wheel:
        entries = {name: wheel.read(name) for name in wheel.namelist() if not name.endswith("/")}
    route_updates_through_ai_lamp(entries)
    entries = localize(entries, catalogs)
    record = next(name for name in entries if name.endswith(".dist-info/RECORD"))
    buffer = io.StringIO()
    writer = csv.writer(buffer, lineterminator="\n")
    for name, data in entries.items():
        if name != record:
            checksum = base64.urlsafe_b64encode(hashlib.sha256(data).digest()).decode().rstrip("=")
            writer.writerow((name, f"sha256={checksum}", len(data)))
    writer.writerow((record, "", ""))
    entries[record] = buffer.getvalue().encode()

    with ZipFile(target, "w", compression=ZIP_DEFLATED) as wheel:
        for name, data in entries.items():
            wheel.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("target", type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parent / "webui-locales"
    catalogs = {code: json.loads((root / f"{code}.json").read_text(encoding="utf-8")) for code in LABELS}
    pack(args.source, args.target, catalogs)
