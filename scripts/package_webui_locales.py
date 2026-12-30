"""Build the AI-Lamp NanoBot wheel from the vendored upstream ARM64 wheel."""

import argparse
import base64
import csv
import gzip
import hashlib
import io
import json
import re
import subprocess
from tempfile import TemporaryDirectory
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo
from webui_background_pack import patch_background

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


def update_email_preset_fields(entries):
    """Apply the selected Email preset to hosts and ports already filled in."""
    original = 'Object.entries(ce.values).filter(([X])=>!(ve[X]??"").trim())'
    for name in entries:
        if name.startswith(DIST) and "/SettingsView-" in name and name.endswith(".js"):
            source = entries[name].decode()
            if source.count(original) != 1:
                continue
            updated = source.replace(original, 'Object.entries(ce.values).filter(([X])=>n.name==="email"||!(ve[X]??"").trim())', 1)
            entries[name] = updated.encode()
            return entries[name]
    raise ValueError("NanoBot 0.5.0 Email preset handler not found uniquely")


def lower_webview_assets(entries, modules_dir):
    """Lower prebuilt assets without changing their filenames or import graph."""
    with TemporaryDirectory() as work:
        source = Path(work) / "source"
        output = Path(work) / "output"
        # NanoBot's main stylesheet is shared with the chat. Keep its original cascade.
        names = [name for name in entries if name.startswith(DIST + "assets/") and
                 (name.endswith(".js") or
                  (name.startswith(DIST + "assets/SettingsView-") and name.endswith(".css")))]
        paths = []
        for name in names:
            path = source / name.removeprefix(DIST)
            path.parent.mkdir(parents=True, exist_ok=True)
            # The loading spinner can skip resetting animation start times on old WebViews.
            contents = entries[name]
            if name.endswith(".js"):
                contents = re.sub(rb"([\w$]+)\.getAnimations\(\)", rb"(\1.getAnimations?.()??[])", contents)
            path.write_bytes(contents)
            paths.append(path)
        subprocess.run(["node", str(modules_dir.parent / "lower.cjs"), source, output, *paths],
                       check=True)
        for name in names:
            contents = (output / name.removeprefix(DIST)).read_bytes()
            entries[name] = contents
            if name + ".gz" in entries:
                entries[name + ".gz"] = gzip.compress(contents, mtime=0)

    polyfill = (modules_dir / "core-js-bundle/minified.js").read_bytes()
    polyfill = re.sub(rb"\n//# sourceMappingURL=[^\n]*", b"", polyfill)
    flex_gap = (modules_dir.parent / "flex-gap.js").read_bytes()
    random_uuid = b"""
if (window.crypto && !window.crypto.randomUUID) {
    window.crypto.randomUUID = function () {
        var bytes = this.getRandomValues(new Uint8Array(16));
        bytes[6] = (bytes[6] & 15) | 64;
        bytes[8] = (bytes[8] & 63) | 128;
        var hex = Array.prototype.map.call(bytes, function (byte) {
            return ('0' + byte.toString(16)).slice(-2);
        }).join('');
        return hex.slice(0, 8) + '-' + hex.slice(8, 12) + '-' + hex.slice(12, 16)
            + '-' + hex.slice(16, 20) + '-' + hex.slice(20);
    };
}
"""
    entries[DIST + "assets/ailamp-webview-polyfills.js"] = polyfill + b";\n" + flex_gap + random_uuid
    entries[DIST + "assets/core-js-LICENSE.txt"] = (modules_dir / "core-js-bundle/LICENSE").read_bytes()


def patch_android_webui_offline_banner(source):
    # Android WebView can report offline while a LAN WebSocket is connected.
    pattern = (r'(?P<prefix>const [\w$]+=)(?P<offline>[\w$]+)\|\|'
               r'(?P<disconnected>[\w$]+)\((?P<status>[\w$]+)\)\|\|'
               r'(?P=status)==="connecting"&&[\w$]+\.current(?=;return)')
    patched, count = re.subn(
        pattern,
        lambda match: match[0].replace(
            match["prefix"] + match["offline"],
            match["prefix"] + match["offline"] + "&&" + match["status"] + '!=="open"',
            1,
        ),
        source,
    )
    if count != 1:
        raise ValueError("NanoBot offline banner condition not found uniquely")
    return patched


def localize(entries, catalogs, webview_modules=None):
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
    preset_patch = b""
    background_patch = b""
    if any(name.startswith("nanobot_ai-0.5.0.dist-info/") for name in entries):
        preset_patch = update_email_preset_fields(entries)
        background_patch = patch_background(entries, DIST, manifest)
    compatibility = b""
    if webview_modules is not None:
        entries[entry] = patch_android_webui_offline_banner(entries[entry].decode()).encode()
        lower_webview_assets(entries, webview_modules)
        legacy_settings = (webview_modules.parent / "legacy-settings.css").read_bytes()
        entries[DIST + "assets/ailamp-legacy-settings.css"] = legacy_settings
        marker = '<script type="module"'
        html = entries[index_path].decode()
        if marker not in html:
            raise ValueError("NanoBot WebUI module entry not found")
        loader = '<script src="/assets/ailamp-webview-polyfills.js"></script>\n    '
        html = html.replace(marker, loader + marker, 1)
        stylesheet = '<link rel="stylesheet" href="/assets/ailamp-legacy-settings.css">'
        entries[index_path] = html.replace("</head>", "    " + stylesheet + "\n  </head>", 1).encode()
        compatibility = b"".join(hashlib.sha256(entries[name]).digest() for name in sorted(entries)
                                 if name.startswith(DIST + "assets/") and name.endswith((".js", ".css")))
    revision = digest(entries[index_path] + entries[entry] + preset_patch + background_patch + compatibility)[:12]
    asset_dir = f"assets-ailamp-{revision}"

    worker_path = DIST + "sw.js"
    worker = entries.get(worker_path)
    if worker:
        worker = re.sub(rb'const CACHE_NAME = `\$\{CACHE_PREFIX\}v\d+`;',
                        f'const CACHE_NAME = `${{CACHE_PREFIX}}ailamp-{revision}`;'.encode(), worker)
        worker = worker.replace(b"  const networkResponse = fetch(request);",
                                b'  const networkResponse = fetch(request, { cache: "no-cache" });')
        entries[worker_path] = worker
        if worker_path + ".gz" in entries:
            entries[worker_path + ".gz"] = gzip.compress(worker, mtime=0)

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


def pack(source, target, catalogs, webview_modules=None):
    with ZipFile(source) as wheel:
        entries = {name: wheel.read(name) for name in wheel.namelist() if not name.endswith("/")}
    route_updates_through_ai_lamp(entries)
    entries = localize(entries, catalogs, webview_modules)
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
    parser.add_argument("--webview-modules", type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parent / "webui-locales"
    catalogs = {code: json.loads((root / f"{code}.json").read_text(encoding="utf-8")) for code in LABELS}
    pack(args.source, args.target, catalogs, args.webview_modules)
