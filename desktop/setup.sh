#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
wheel=nanobot_ai-0.5.0-py3-none-any.whl
mkdir -p .build
python3 ../scripts/package_webui_locales.py "../app/$wheel" ".build/$wheel"
uv venv --allow-existing --python 3.12 .venv
uv pip install --python .venv/bin/python 'PySide6==6.11.3' 'sqlite-vec==0.1.9'
uv pip install --python .venv/bin/python --reinstall-package nanobot-ai ".build/$wheel"
