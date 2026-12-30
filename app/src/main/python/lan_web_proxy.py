"""Authenticated, same-subnet browser access to the Android loopback WebUI."""

import asyncio
import base64
import io
import ipaddress
import json
from contextlib import suppress
from threading import Lock, Thread

HOP_HEADERS = {
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te",
    "trailer", "transfer-encoding", "upgrade",
}
PRIVATE_NETWORKS = tuple(map(ipaddress.IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))
_LOCK = Lock()
_worker = None
_stop = None


def _headers(values, excluded=()):
    from multidict import CIMultiDict
    connection = {part.strip().lower() for value in values.getall("Connection", [])
                  for part in value.split(",")}
    return CIMultiDict((key, value) for key, value in values.items()
                       if key.lower() not in HOP_HEADERS | connection
                       and key.lower() not in excluded
                       and not key.lower().startswith("sec-websocket-"))


class LanProxy:
    def __init__(self, address, subnet, web_port, external_port, allow_browser):
        self.address = address
        self.subnet = subnet
        self.origin = f"http://{address}:{external_port}"
        self.host = f"{address}:{external_port}"
        self.upstream = f"http://127.0.0.1:{web_port}"
        self.allow_browser = allow_browser

    async def handle(self, request):
        from aiohttp import web

        try:
            peer = ipaddress.IPv4Address(request.remote)
        except (ValueError, TypeError):
            raise web.HTTPForbidden()
        if peer not in self.subnet or request.host != self.host:
            raise web.HTTPForbidden()
        origin = request.headers.get("Origin")
        if origin is not None and origin != self.origin:
            raise web.HTTPForbidden()
        if request.headers.get("Sec-Fetch-Site") == "cross-site":
            raise web.HTTPForbidden()
        from remote_management import ROOT, WEB_COOKIE, current
        service = current()
        if request.path.startswith(ROOT + "/"):
            if service is None:
                raise web.HTTPServiceUnavailable()
            return await service.handle(request)
        linked_token = request.cookies.get(WEB_COOKIE)
        if linked_token is not None:
            if service is None or not service.valid_chat_session(linked_token):
                raise web.HTTPUnauthorized()
        elif not self.allow_browser:
            raise web.HTTPUnauthorized(text="Use a linked AI-Lamp device, or allow browser access on the receiving device.")
        if request.method not in {"GET", "HEAD", "OPTIONS"} and origin != self.origin:
            raise web.HTTPForbidden()
        if request.can_read_body:
            if request.headers.get("Content-Encoding"):
                raise web.HTTPUnsupportedMediaType()
            if request.content_length is None:
                raise web.HTTPLengthRequired()
        websocket = request.headers.get("Upgrade", "").lower() == "websocket"
        if request.path == "/" and not websocket:
            raise web.HTTPFound("/webui/")

        headers = _headers(request.headers, {
            "host", "cookie", "content-length", "expect", "forwarded",
            "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-real-ip",
        })
        if request.can_read_body:
            headers["Content-Length"] = str(request.content_length)
        bootstrap = request.path == "/webui/bootstrap"
        if bootstrap:
            headers["Accept-Encoding"] = "identity"
        else:
            headers["Host"] = self.host
            headers["X-Forwarded-For"] = str(peer)
        url = self.upstream + request.rel_url.raw_path_qs
        if websocket:
            if origin != self.origin:
                raise web.HTTPForbidden()
            check_session = (lambda: service.valid_chat_session(linked_token)) if linked_token is not None else None
            return await self.websocket(request, url, headers, check_session)
        return await self.http(request, url, headers, bootstrap)

    async def http(self, request, url, headers, bootstrap):
        from aiohttp import ClientError, web
        from yarl import URL

        try:
            async with self.client.request(
                request.method, URL(url, encoded=True), headers=headers,
                data=request.content.iter_chunked(64 * 1024) if request.can_read_body else None,
                allow_redirects=False,
            ) as upstream:
                outgoing = _headers(upstream.headers, {"set-cookie"})
                if bootstrap and upstream.status == 200 and request.method == "GET":
                    payload = json.loads(await upstream.read())
                    if "ws_path" in payload:
                        payload["ws_url"] = f"ws://{self.host}{payload['ws_path']}"
                    return web.json_response(payload, headers={"Cache-Control": "no-store"})
                if outgoing.get("Location", "").startswith(self.upstream + "/"):
                    outgoing["Location"] = outgoing["Location"][len(self.upstream):]
                response = web.StreamResponse(status=upstream.status, headers=outgoing)
                await response.prepare(request)
                if request.method != "HEAD":
                    async for chunk in upstream.content.iter_chunked(64 * 1024):
                        await response.write(chunk)
                await response.write_eof()
                return response
        except ClientError as error:
            raise web.HTTPBadGateway() from error

    async def websocket(self, request, url, headers, check_session):
        from aiohttp import ClientError, WSMsgType, web
        from yarl import URL

        protocols = tuple(part.strip() for part in request.headers.get("Sec-WebSocket-Protocol", "").split(",")
                          if part.strip())
        try:
            upstream = await self.client.ws_connect(URL(url, encoded=True), headers=headers, protocols=protocols)
        except ClientError as error:
            raise web.HTTPBadGateway() from error
        async with upstream:
            browser = web.WebSocketResponse(protocols=(upstream.protocol,) if upstream.protocol else ())
            await browser.prepare(request)

            async def relay(source, target):
                async for message in source:
                    if message.type == WSMsgType.TEXT:
                        await target.send_str(message.data)
                    elif message.type == WSMsgType.BINARY:
                        await target.send_bytes(message.data)

            forward = asyncio.create_task(relay(browser, upstream))
            reverse = asyncio.create_task(relay(upstream, browser))
            tasks = [forward, reverse]
            if check_session is not None:
                async def watch_session():
                    while check_session():
                        await asyncio.sleep(2)
                    await browser.close(code=1008, message=b"Session ended")
                tasks.append(asyncio.create_task(watch_session()))
            try:
                await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)
                await browser.close()
            return browser


async def _serve(proxies, port, ready, result):
    from aiohttp import ClientSession, DummyCookieJar, ClientTimeout, web

    stopping = asyncio.Event()
    result["stop"] = (asyncio.get_running_loop(), stopping)
    application = web.Application(client_max_size=360 * 1024)
    by_host = {proxy.host: proxy for proxy in proxies}

    async def dispatch(request):
        proxy = by_host.get(request.host)
        if proxy is None or request.transport.get_extra_info("sockname")[0] != proxy.address:
            raise web.HTTPForbidden()
        return await proxy.handle(request)

    application.router.add_route("*", "/{path:.*}", dispatch)
    async with ClientSession(auto_decompress=False, cookie_jar=DummyCookieJar(),
                             timeout=ClientTimeout(total=None, connect=5, sock_read=180)) as client:
        for proxy in proxies:
            proxy.client = client
        runner = web.AppRunner(application, access_log=None, shutdown_timeout=0.25)
        await runner.setup()
        try:
            for proxy in proxies:
                await web.TCPSite(runner, str(proxy.address), port).start()
            result["started"] = True
            ready.set()
            await stopping.wait()
        finally:
            await runner.cleanup()


def configure(address="", prefix=0, web_port=0, external_port=0, allow_browser=False):
    return configure_interfaces([(address, prefix)] if address else [], web_port, external_port, allow_browser)


def configure_interfaces(bindings, web_port, external_port, allow_browser=False):
    """Replace listeners for the explicitly enabled interface addresses."""
    from threading import Event

    global _worker, _stop
    with _LOCK:
        if _worker and _stop:
            loop, stopping = _stop
            with suppress(RuntimeError):
                loop.call_soon_threadsafe(stopping.set)
            _worker.join(timeout=3)
            if _worker.is_alive():
                raise RuntimeError("The previous LAN listener did not stop")
        _worker = _stop = None
        proxies = []
        for binding in bindings:
            address, prefix = binding[:2]
            browser_allowed = binding[2] if len(binding) == 3 else allow_browser
            subnet = ipaddress.IPv4Network(f"{address}/{prefix}", strict=False)
            if not any(subnet.subnet_of(private) for private in PRIVATE_NETWORKS):
                raise ValueError("LAN access requires a private IPv4 subnet")
            proxies.append(LanProxy(address, subnet, web_port, external_port, browser_allowed))
        if not proxies:
            return ""
        ready = Event()
        result = {}

        def serve():
            try:
                asyncio.run(_serve(proxies, external_port, ready, result))
            except Exception as error:
                result["error"] = error
            finally:
                ready.set()

        _worker = Thread(target=serve, name="AI-Lamp LAN WebUI", daemon=True)
        _worker.start()
        ready.wait()
        _stop = result.get("stop")
        if not result.get("started"):
            raise RuntimeError("Could not start the LAN WebUI") from result.get("error")
        return proxies[0].origin + "/webui/"



def configure_json(bindings, web_port, external_port, allow_browser=False):
    return configure_interfaces(json.loads(bindings), web_port, external_port, allow_browser)

def qr_png(url):
    import qrcode

    image = qrcode.make(url)
    output = io.BytesIO()
    image.save(output, format="PNG")
    return base64.b64encode(output.getvalue()).decode("ascii")
