#!/bin/bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.."
desktop="$PWD/desktop"
packaging="$desktop/packaging/linux"
tool=${APPIMAGETOOL:-appimagetool}
wheel=$(sed -n 's/^wheel=//p' "$desktop/setup.sh")
build="$desktop/.build"
mkdir -p "$build"
stage=$(mktemp -d "$build/linux-appdir.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
chmod 755 "$stage"

export UV_PYTHON_INSTALL_DIR="$build/linux-python"
UV_PYTHON_BIN_DIR="$build/linux-bin" uv python install 3.12
python=$(uv python find --python-preference only-managed 3.12)
python_root=$(dirname "$(dirname "$python")")
cp -a -- "$python_root" "$stage/python"
python3 scripts/package_webui_locales.py "app/$wheel" "$build/$wheel"
uv pip install --python "$python" --target "$stage/python/lib/python3.12/site-packages" \
    'PySide6==6.11.3' 'sqlite-vec==0.1.9' "$build/$wheel"

mkdir -p "$stage/desktop" "$stage/app/src/main/"{assets,res/raw}
cp -a desktop/ailamp_desktop "$stage/desktop/"
cp -a app/src/main/python "$stage/app/src/main/"
cp -a app/src/main/assets/prompt_templates "$stage/app/src/main/assets/"
cp app/src/main/assets/{config_template.json,alamp_config_template.json,sessions_template.sqlite3} "$stage/app/src/main/assets/"
cp app/src/main/res/raw/diagnostic_speech.wav "$stage/app/src/main/res/raw/"
for strings in app/src/main/res/values*/strings.xml; do
    install -D "$strings" "$stage/$strings"
done
find "$stage" -type d -name __pycache__ -prune -exec rm -rf {} +
install "$packaging/AppRun" "$stage/AppRun"
install -m 644 "$packaging/ai-lamp.desktop" "$stage/ai-lamp.desktop"
install -m 644 desktop/ailamp_desktop/assets/ai-lamp.png "$stage/ai-lamp.png"
cat /proc/sys/kernel/random/uuid > "$stage/.build-id"

output="$packaging/output"
mkdir -p "$output"
ARCH=x86_64 APPIMAGE_EXTRACT_AND_RUN=1 "$tool" --comp zstd \
    "$stage" "$output/AI-Lamp-x86_64.AppImage"
