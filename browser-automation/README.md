# Browser automation server

Самостоятельный проект локального MCP-сервера для браузерного профиля Chromium на этом компьютере.

## Текущее поведение

Сервер слушает только `127.0.0.1:8765`. Профиль Chromium хранится в `~/.config/stealth-chromium-mcp`; видимое окно открывается отдельным helper. Пока MCP предоставляет только чтение страниц через `stealth_fetch`.

Интерактивное управление вкладками, кнопками, формами и системным окном выбора файла ещё не включено.

## Запуск

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
```

Системный Chromium MCP должен быть установлен в `/opt/mcp-chromium-desktop-1259/chrome` и `/opt/mcp-chromium-1259/chrome-headless-shell`.

CLI-обёртка чтения страниц: `bin/stealth-fetch`.
