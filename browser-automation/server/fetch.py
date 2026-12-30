#!/usr/bin/env python3
"""Stealth browser fetch — обходит антибот-защиту через Playwright + stealth."""

import sys
import json
import asyncio
from playwright.async_api import async_playwright
from playwright_stealth import Stealth

async def fetch(url: str, extract: str | None = None, wait_ms: int = 3000):
    """Загружает страницу через stealth-браузер и возвращает содержимое."""
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=[
                '--no-sandbox',
                '--disable-dev-shm-usage',
            ]
        )
        context = await browser.new_context(
            user_agent='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36',
            viewport={'width': 1920, 'height': 1080},
            locale='ru-RU',
            timezone_id='Europe/Warsaw',
        )
        page = await context.new_page()

        # Применяем stealth-патчи (все evasions)
        stealth = Stealth(
            chrome_app=True, chrome_csi=True, chrome_load_times=True,
            chrome_runtime=True, hairline=True, iframe_content_window=True,
            media_codecs=True, navigator_hardware_concurrency=4,
            navigator_languages=True, navigator_permissions=True,
            navigator_platform=True, navigator_plugins=True,
            navigator_user_agent=True, navigator_user_agent_data=True,
            navigator_vendor=True, navigator_webdriver=True,
            webgl_vendor=True,
        )
        await stealth.apply_stealth_async(page)

        try:
            await page.goto(url, wait_until='domcontentloaded', timeout=30000)
            # Ждём пока пройдут челленджи
            await asyncio.sleep(wait_ms / 1000.0)

            result = {}
            result['url'] = page.url
            result['title'] = await page.title()

            if extract:
                # Выполняем JavaScript для извлечения
                text = await page.evaluate(extract)
                result['extracted'] = text
            else:
                result['text'] = await page.inner_text('body')

        except Exception as e:
            result = {'error': str(e), 'url': url}
        finally:
            await browser.close()

    return result

def main():
    if len(sys.argv) < 2:
        print("Usage: fetch.py <url> [--extract <js>] [--wait-ms <ms>] [--json]")
        sys.exit(1)

    url = sys.argv[1]
    extract = None
    wait_ms = 3000
    json_out = False

    args = sys.argv[2:]
    i = 0
    while i < len(args):
        if args[i] == '--extract' and i + 1 < len(args):
            extract = args[i + 1]
            i += 2
        elif args[i] == '--wait-ms' and i + 1 < len(args):
            wait_ms = int(args[i + 1])
            i += 2
        elif args[i] == '--json':
            json_out = True
            i += 1
        else:
            i += 1

    result = asyncio.run(fetch(url, extract, wait_ms))

    if json_out:
        json.dump(result, sys.stdout, ensure_ascii=False, indent=2)
    else:
        print(f"URL: {result.get('url', url)}")
        print(f"Title: {result.get('title', 'N/A')}")
        if 'error' in result:
            print(f"ERROR: {result['error']}")
        elif 'extracted' in result:
            print(result['extracted'])
        else:
            text = result.get('text', '')[:3000]
            print(text)

if __name__ == '__main__':
    main()
