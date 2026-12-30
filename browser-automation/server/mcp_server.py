#!/usr/bin/env python3
"""Local Streamable HTTP MCP service for Playwright stealth fetches."""

import argparse
import asyncio
import ipaddress
import json
import os
import socket
from pathlib import Path
from urllib.parse import urlsplit

import uvicorn
from mcp.server import Server
from mcp.types import (
    CallToolResult,
    CallToolRequestParams,
    ListToolsResult,
    PaginatedRequestParams,
    ServerCapabilities,
    TextContent,
    Tool,
)
from playwright.async_api import async_playwright
from playwright_stealth import Stealth

HOST = os.getenv("STEALTH_MCP_HOST", "127.0.0.1")
PORT = int(os.getenv("STEALTH_MCP_PORT", "8765"))
CHROMIUM_PROFILE = Path(os.getenv("STEALTH_CHROMIUM_PROFILE", str(Path.home() / ".config/stealth-chromium-mcp")))
BROWSER_LOCK = asyncio.Lock()
MAX_WAIT_MS = 10_000
MAX_EXTRACT_CHARS = 20_000

TOOLS = [
    Tool(
        name="stealth_fetch",
        description=(
            "Загружает публичную HTTP(S)-страницу через Playwright с anti-bot evasions "
            "и возвращает текст. Используй, когда обычный web_fetch блокируется."
        ),
        inputSchema={
            "type": "object",
            "properties": {
                "url": {"type": "string", "description": "Адрес публичной страницы"},
                "extract_js": {
                    "type": "string",
                    "description": "JavaScript для извлечения значения со страницы; пустая строка возвращает текст страницы.",
                    "default": "",
                },
                "wait_ms": {
                    "type": "integer",
                    "description": "Ожидание после загрузки в миллисекундах (0–10000, по умолчанию 3000).",
                    "default": 3000,
                    "minimum": 0,
                    "maximum": MAX_WAIT_MS,
                },
            },
            "required": ["url"],
        },
    )
]


def _validate_url_syntax(url: str) -> str:
    parsed = urlsplit(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError("Разрешены только полные адреса http:// и https://")
    if parsed.username is not None or parsed.password is not None:
        raise ValueError("Адрес с логином или паролем запрещён")
    return parsed.hostname.rstrip(".").lower()


def _is_public_ip(value: str) -> bool:
    address = ipaddress.ip_address(value)
    return address.is_global


async def _check_public_host(host: str, cache: dict[str, bool]) -> bool:
    host = host.rstrip(".").lower()
    if host in cache:
        return cache[host]
    try:
        try:
            ipaddress.ip_address(host)
            addresses = [host]
        except ValueError:
            records = await asyncio.to_thread(
                socket.getaddrinfo, host, None, type=socket.SOCK_STREAM
            )
            addresses = list({record[4][0] for record in records})
        allowed = bool(addresses) and all(_is_public_ip(addr) for addr in addresses)
    except (OSError, ValueError):
        allowed = False
    cache[host] = allowed
    return allowed


VISIBLE_SOCKET = Path(f"/run/user/{os.getuid()}/chromium-mcp/control.sock")


async def fetch_visible_page(context, url, wait_ms, public_hosts):
    session = await context.new_cdp_session(context.pages[0])
    try:
        async with context.expect_page(timeout=5000) as opened:
            await session.send("Target.createTarget", {"url": "about:blank", "background": True})
        page = await opened.value
    finally:
        await session.detach()
    try:
        async def guard_request(route):
            try:
                host = _validate_url_syntax(route.request.url)
                allowed = await _check_public_host(host, public_hosts)
            except ValueError:
                allowed = False
            if allowed:
                await route.continue_()
            else:
                await route.abort("blockedbyclient")
        await page.route("**/*", guard_request)
        await page.goto(url, wait_until="domcontentloaded", timeout=25_000)
        await asyncio.sleep(wait_ms / 1000)
        return {"url": page.url, "title": await page.title(),
                "text": (await page.locator("body").inner_text(timeout=3000))[:10000]}
    finally:
        await page.close()


async def stealth_fetch(url: str, extract_js: str = "", wait_ms: int = 3000) -> dict:
    host = _validate_url_syntax(url)
    if not isinstance(wait_ms, int) or isinstance(wait_ms, bool) or not 0 <= wait_ms <= MAX_WAIT_MS:
        raise ValueError(f"wait_ms должен быть целым числом от 0 до {MAX_WAIT_MS}")
    if not isinstance(extract_js, str) or len(extract_js) > MAX_EXTRACT_CHARS:
        raise ValueError(f"extract_js должен быть строкой не длиннее {MAX_EXTRACT_CHARS} символов")

    public_hosts: dict[str, bool] = {}
    if not await _check_public_host(host, public_hosts):
        raise ValueError("Адрес должен указывать на публичный IP; локальные и внутренние сети запрещены")

    async with BROWSER_LOCK:
        try:
            reader, writer = await asyncio.open_unix_connection(str(VISIBLE_SOCKET))
        except (FileNotFoundError, ConnectionRefusedError):
            if (CHROMIUM_PROFILE / "SingletonLock").is_symlink():
                raise RuntimeError("Профиль занят. Перезапусти окно через ярлык Chromium MCP Profile.")
        else:
            try:
                if extract_js:
                    raise ValueError("В видимом режиме доступно чтение текста без extract_js.")
                writer.write((json.dumps({"url": url, "wait_ms": wait_ms}) + "\n").encode())
                await writer.drain()
                result = json.loads(await asyncio.wait_for(reader.readline(), timeout=40))
                if "error" in result:
                    raise RuntimeError(result["error"])
                return result
            finally:
                writer.close()
                await writer.wait_closed()
        async with async_playwright() as p:
            context = await p.chromium.launch_persistent_context(
                user_data_dir=str(CHROMIUM_PROFILE),
                headless=True,
                timeout=15_000,
                chromium_sandbox=True,
                executable_path="/opt/mcp-chromium-1259/chrome-headless-shell",
                args=["--disable-dev-shm-usage", "--disable-gpu"],
                viewport={"width": 1920, "height": 1080},
                locale="ru-RU",
                timezone_id="Europe/Warsaw",
                service_workers="block",
            )
            try:
                page = await context.new_page()

                async def guard_request(route):
                    request_url = route.request.url
                    try:
                        request_host = _validate_url_syntax(request_url)
                        safe = await _check_public_host(request_host, public_hosts)
                    except ValueError:
                        safe = False
                    if safe:
                        await route.continue_()
                    else:
                        await route.abort("blockedbyclient")

                await page.route("**/*", guard_request)
                stealth = Stealth(
                    chrome_app=True,
                    chrome_csi=True,
                    chrome_load_times=True,
                    chrome_runtime=True,
                    hairline=True,
                    iframe_content_window=True,
                    media_codecs=True,
                    navigator_hardware_concurrency=4,
                    navigator_languages_override=("ru-RU", "ru"),
                    navigator_permissions=True,
                    navigator_platform_override="Linux x86_64",
                    navigator_plugins=True,
                    navigator_user_agent=True,
                    navigator_user_agent_data=True,
                    navigator_vendor=True,
                    navigator_webdriver=True,
                    webgl_vendor=True,
                )
                await stealth.apply_stealth_async(page)

                await page.goto(url, wait_until="domcontentloaded", timeout=25_000)
                await asyncio.sleep(wait_ms / 1000)
                result = {"url": page.url, "title": await page.title()}
                if extract_js:
                    value = await page.evaluate(extract_js)
                    result["extracted"] = "" if value is None else str(value)
                else:
                    result["text"] = await page.locator("body").inner_text()
                return result
            finally:
                await context.close()


server = Server("stealth-browser")


async def handle_list_tools(ctx, params: PaginatedRequestParams) -> ListToolsResult:
    return ListToolsResult(tools=TOOLS)


async def handle_call_tool(ctx, params: CallToolRequestParams) -> CallToolResult:
    if params.name != "stealth_fetch":
        return CallToolResult(
            content=[TextContent(type="text", text=f"Unknown tool: {params.name}")],
            isError=True,
        )
    args = params.arguments or {}
    url = args.get("url", "")
    try:
        result = await stealth_fetch(
            url=url,
            extract_js=args.get("extract_js", ""),
            wait_ms=args.get("wait_ms", 3000),
        )
    except Exception as exc:
        return CallToolResult(
            content=[TextContent(type="text", text=f"Ошибка при загрузке {url}: {exc}")],
            isError=True,
        )

    value = result["extracted"] if "extracted" in result else result.get("text", "")
    if len(value) > 10_000:
        value = value[:10_000] + f"\n\n... [обрезано, всего {len(value)} символов]"
    output = f"URL: {result.get('url', url)}\nЗаголовок: {result.get('title', 'N/A')}\n\n{value}"
    return CallToolResult(content=[TextContent(type="text", text=output)])


server.add_request_handler("tools/list", PaginatedRequestParams, handle_list_tools)
server.add_request_handler("tools/call", CallToolRequestParams, handle_call_tool)
app = server.streamable_http_app(
    streamable_http_path="/mcp",
    json_response=True,
    stateless_http=True,
    host=HOST,
)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default=HOST)
    parser.add_argument("--port", type=int, default=PORT)
    args = parser.parse_args()
    if args.host not in ("127.0.0.1", "localhost", "::1"):
        raise SystemExit("По соображениям безопасности сервис разрешено привязывать только к loopback")
    uvicorn.run(app, host=args.host, port=args.port, log_level="info")


if __name__ == "__main__":
    main()
