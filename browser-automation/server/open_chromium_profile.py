#!/usr/bin/env python3
"""Open the persistent Playwright Chromium profile for manual sign-in."""
import asyncio
import os
import json
import re
import signal
import subprocess
import tempfile
from mcp_server import VISIBLE_SOCKET, fetch_visible_page, _validate_url_syntax, _check_public_host
from pathlib import Path
from playwright.async_api import async_playwright

PROFILE = Path(os.getenv("STEALTH_CHROMIUM_PROFILE", str(Path.home() / ".config/stealth-chromium-mcp")))

async def move_to_fourth_workspace():
    try:
        desktop = subprocess.check_output(["wmctrl", "-d"], text=True).split()
        # A viewport can span several monitors. xdotool reports only one monitor.
        screen = subprocess.check_output(["xrandr", "--current"], text=True).splitlines()[0]
        dimensions = re.search(r"current (\d+) x (\d+)", screen)
        if not dimensions:
            return
        width = int(dimensions.group(1))
        viewport_x = int(desktop[desktop.index("VP:") + 1].split(",")[0])
        total_width = int(desktop[desktop.index("DG:") + 1].split("x")[0])
        if total_width < 4 * width:
            return
        for _ in range(50):
            windows = subprocess.check_output(["wmctrl", "-lGx"], text=True).splitlines()
            for window in windows:
                # Chromium's WM_CLASS can change between builds. The profile path
                # remains part of the class for this persistent browser window.
                if str(PROFILE) in window:
                    window_id = window.split()[0]
                    # Chromium can restore its saved geometry just after mapping.
                    # Wait for that and verify the window lands on screen four.
                    await asyncio.sleep(1)
                    for _ in range(5):
                        desktop = subprocess.check_output(["wmctrl", "-d"], text=True).split()
                        viewport_x = int(desktop[desktop.index("VP:") + 1].split(",")[0])
                        target_x = 3 * width + min(320, width // 8) - viewport_x
                        subprocess.run(["wmctrl", "-i", "-r", window_id, "-e", f"0,{target_x},80,-1,-1"], check=True)
                        await asyncio.sleep(0.5)
                        desktop = subprocess.check_output(["wmctrl", "-d"], text=True).split()
                        viewport_x = int(desktop[desktop.index("VP:") + 1].split(",")[0])
                        updated = subprocess.check_output(["wmctrl", "-lGx"], text=True).splitlines()
                        for line in updated:
                            parts = line.split()
                            if parts[0] == window_id and 3 * width <= int(parts[2]) + viewport_x < 4 * width:
                                return
                    return
            await asyncio.sleep(0.1)
    except (OSError, ValueError, subprocess.SubprocessError):
        return


def clear_stale_crash_marker(profile):
    """Clear a retained crash marker only after Chromium has released its lock."""
    if os.path.lexists(profile / "SingletonLock"):
        return
    preferences = profile / "Default" / "Preferences"
    try:
        original = preferences.read_bytes()
        data = json.loads(original)
        if data.get("profile", {}).get("exit_type") != "Crashed":
            return
        data["profile"]["exit_type"] = "Normal"
        # Keep the original preferences in case session recovery is needed.
        with tempfile.NamedTemporaryFile(
            dir=preferences.parent, prefix="Preferences.before-exit-marker-", delete=False
        ) as backup:
            backup.write(original)
        with tempfile.NamedTemporaryFile(
            dir=preferences.parent, prefix=".Preferences-", delete=False
        ) as replacement:
            replacement.write(json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode())
            replacement.flush()
            os.fsync(replacement.fileno())
        os.replace(replacement.name, preferences)
        print(f"Cleared retained crash marker; backup {backup.name}", flush=True)
    except (OSError, ValueError, TypeError) as exc:
        print(f"Could not clear retained crash marker: {exc}", flush=True)


async def run_browser():
    async with async_playwright() as p:
        context = await p.chromium.launch_persistent_context(
            user_data_dir=str(PROFILE),
            headless=False,
            executable_path="/opt/mcp-chromium-desktop-1259/chrome",
            timeout=30_000,
            chromium_sandbox=True,
            handle_sigint=False,
            handle_sigterm=False,
            handle_sighup=False,
            ignore_default_args=["--disable-extensions"],
            args=["--disable-dev-shm-usage"],
            no_viewport=True,
        )
        await move_to_fourth_workspace()
        closed = asyncio.Event()
        loop = asyncio.get_running_loop()
        requested_shutdown = False

        def request_shutdown():
            nonlocal requested_shutdown
            requested_shutdown = True
            closed.set()

        for shutdown_signal in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            loop.add_signal_handler(shutdown_signal, request_shutdown)
        context.on("close", lambda _: closed.set())

        async def close_if_no_pages():
            await asyncio.sleep(0.2)
            if not context.pages:
                request_shutdown()

        def watch_page(page):
            page.on("close", lambda _: loop.create_task(close_if_no_pages()))

        for page in context.pages:
            watch_page(page)
        context.on("page", watch_page)
        async def fetch(reader, writer):
            try:
                request = json.loads(await asyncio.wait_for(reader.readline(), timeout=3))
                url = request["url"]
                wait_ms = request["wait_ms"]
                host = _validate_url_syntax(url)
                hosts = {}
                if type(wait_ms) is not int or not 0 <= wait_ms <= 10000:
                    raise ValueError("Недопустимое время ожидания")
                if not await _check_public_host(host, hosts):
                    raise ValueError("Требуется публичный адрес")
                result = await asyncio.wait_for(fetch_visible_page(context, url, wait_ms, hosts), timeout=39)
            except Exception as exc:
                result = {"error": str(exc) or type(exc).__name__}
            try:
                writer.write((json.dumps(result, ensure_ascii=False) + "\n").encode())
                await writer.drain()
            finally:
                writer.close()

        VISIBLE_SOCKET.parent.mkdir(mode=0o700, exist_ok=True)
        VISIBLE_SOCKET.unlink(missing_ok=True)
        server = await asyncio.start_unix_server(fetch, path=str(VISIBLE_SOCKET))
        VISIBLE_SOCKET.chmod(0o600)
        try:
            async with server:
                await closed.wait()
                # Let the last-page close handler distinguish a window close
                # from an unexpected browser disconnect.
                await asyncio.sleep(0.25)
        finally:
            VISIBLE_SOCKET.unlink(missing_ok=True)
            # Flush Chromium's profile and session state before the Playwright
            # driver exits, including when the launcher receives a signal.
            await context.close()
            for shutdown_signal in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
                loop.remove_signal_handler(shutdown_signal)
    return requested_shutdown


async def main():
    if await run_browser():
        # Playwright has stopped and Chromium must have released its profile.
        clear_stale_crash_marker(PROFILE)

if __name__ == "__main__":
    asyncio.run(main())
