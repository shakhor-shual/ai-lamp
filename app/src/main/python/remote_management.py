"""Owner-device access to the AI-Lamp management API."""

import base64
import binascii
import hashlib
import hmac
import json
import re
import secrets
import time
from pathlib import Path
from threading import RLock

ROOT = "/_ailamp/api/v1"
DOMAIN = "ailamp-remote-v1"
WEB_COOKIE = "ailamp_remote_session"
DEVICE_ID = re.compile(r"[a-f0-9]{64}")


class RemoteManagement:
    def __init__(self, data_dir, trust_file, identity, switch_profile, language_fields, bridge=None):
        self.data_dir = data_dir
        self.path = Path(trust_file)
        self.identity = identity
        self.switch_profile = switch_profile
        self.language_fields = language_fields
        self.bridge = bridge
        self.lock = RLock()
        self.code = None
        self.challenges = {}
        self.sessions = {}
        self.chat_sessions = {}

    def _devices(self):
        try:
            return json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return {}

    def _save(self, devices):
        from nanobot.utils.file_io import write_text_atomic

        write_text_atomic(self.path, json.dumps(devices, ensure_ascii=False) + "\n")

    def local_pairing_code(self):
        with self.lock:
            value = f"{secrets.randbelow(1_000_000):06d}"
            self.code = (value, time.monotonic() + 300, 5)
            return value

    def local_devices(self):
        with self.lock:
            return json.dumps([{"id": identity, "name": item["name"]}
                               for identity, item in self._devices().items()], ensure_ascii=False)

    def local_revoke(self, device_id):
        with self.lock:
            devices = self._devices()
            if devices.pop(device_id, None) is not None:
                self._save(devices)
            for token, (owner, _) in list(self.sessions.items()):
                if owner == device_id:
                    del self.sessions[token]
                    if self.bridge is not None:
                        self.bridge.microphoneLease(token, False)
            self.chat_sessions = {key: value for key, value in self.chat_sessions.items() if value[0] in self.sessions}

    def _prune(self, now):
        for entries in (self.challenges, self.sessions, self.chat_sessions):
            for key, value in list(entries.items()):
                if value[-1] <= now:
                    del entries[key]

    def _challenge(self, values):
        from aiohttp import web

        device_id = values.get("device_id")
        if not isinstance(device_id, str) or not DEVICE_ID.fullmatch(device_id):
            raise web.HTTPBadRequest()
        with self.lock:
            now = time.monotonic()
            self._prune(now)
            if len(self.challenges) >= 128:
                raise web.HTTPTooManyRequests()
            nonce = secrets.token_hex(24)
            self.challenges[nonce] = (device_id, now + 30)
            return {"nonce": nonce, "device_id": self.identity, "domain": DOMAIN}

    def _session(self, values):
        from aiohttp import web
        from cryptography.exceptions import InvalidSignature
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec

        nonce = values.get("nonce")
        proof = values.get("proof")
        if not isinstance(nonce, str) or not isinstance(proof, str) or len(proof) > 160:
            raise web.HTTPBadRequest()
        with self.lock:
            now = time.monotonic()
            self._prune(now)
            challenge = self.challenges.pop(nonce, None)
            if challenge is None:
                raise web.HTTPUnauthorized()
            device_id, _ = challenge
            devices = self._devices()
            existing = devices.get(device_id)
            if existing is None:
                code = values.get("pairing_code")
                key = values.get("public_key")
                name = values.get("name")
                if not isinstance(key, str) or len(key) > 256 or not isinstance(name, str) or not name.strip() or len(name) > 80:
                    raise web.HTTPBadRequest()
                invitation = self.code
                if invitation is None or invitation[1] <= now:
                    self.code = None
                    raise web.HTTPUnauthorized()
                pin, expires, remaining = invitation
                if not isinstance(code, str) or not re.fullmatch(r"[0-9]{6}", code) or not hmac.compare_digest(code, pin):
                    self.code = (pin, expires, remaining - 1) if remaining > 1 else None
                    raise web.HTTPUnauthorized()
            else:
                key = existing["key"]
            try:
                encoded = base64.b64decode(key, validate=True)
                if hashlib.sha256(encoded).hexdigest() != device_id:
                    raise ValueError()
                public_key = serialization.load_der_public_key(encoded)
                if not isinstance(public_key, ec.EllipticCurvePublicKey) or not isinstance(public_key.curve, ec.SECP256R1):
                    raise ValueError()
                message = f"{DOMAIN}:{self.identity}:{device_id}:{nonce}".encode()
                public_key.verify(base64.b64decode(proof, validate=True), message, ec.ECDSA(hashes.SHA256()))
            except (ValueError, TypeError, binascii.Error, InvalidSignature):
                raise web.HTTPUnauthorized() from None
            if len(self.sessions) >= 128:
                raise web.HTTPTooManyRequests()
            if existing is None:
                devices[device_id] = {"key": key, "name": name.strip()}
                self._save(devices)
                self.code = None
            token = secrets.token_urlsafe(32)
            self.sessions[token] = (device_id, now + 3600)
            return {"token": token, "expires_in": 3600}

    def valid_session(self, token):
        with self.lock:
            self._prune(time.monotonic())
            session = self.sessions.get(token)
            return bool(session and session[0] in self._devices())

    def _authorize(self, request):
        from aiohttp import web

        header = request.headers.get("Authorization", "")
        if not header.startswith("Bearer ") or not self.valid_session(header[7:]):
            raise web.HTTPUnauthorized()
        return header[7:]

    def valid_chat_session(self, token):
        from agent_sync_android import current_agent
        import sqlite3

        with self.lock:
            self._prune(time.monotonic())
            session = self.chat_sessions.get(token)
            if session is None or not self.valid_session(session[0]):
                return False
            try:
                return current_agent() == session[1]
            except (sqlite3.Error, ValueError):
                return False

    def _open_chat(self, token, agent_id):
        from aiohttp import web
        from agent_sync_android import current_agent

        with self.lock:
            if not self.valid_session(token):
                raise web.HTTPUnauthorized()
            active_agent = current_agent()
            if active_agent is None:
                raise web.HTTPServiceUnavailable()
            if active_agent != agent_id:
                raise web.HTTPConflict()
            device_id, expires = self.sessions[token]
            for existing, (parent, _, _) in list(self.chat_sessions.items()):
                if self.sessions.get(parent, (None,))[0] == device_id:
                    del self.chat_sessions[existing]
            web_token = secrets.token_urlsafe(32)
            self.chat_sessions[web_token] = (token, agent_id, expires)
            return {"token": web_token}

    async def handle(self, request):
        import asyncio
        from aiohttp import web

        method = request.method
        path = request.path[len(ROOT):]
        if method not in {"GET", "POST", "PATCH", "DELETE"}:
            raise web.HTTPMethodNotAllowed(method, ["GET", "POST", "PATCH", "DELETE"])
        handshake = method == "POST" and path in {"/challenge", "/session"}
        token = None if handshake else self._authorize(request)
        values = {}
        if method in {"POST", "PATCH"}:
            if request.content_type != "application/json" or request.headers.get("Content-Encoding"):
                raise web.HTTPUnsupportedMediaType()
            maximum = (360 * 1024 if path.endswith("/avatar")
                       else 256 * 1024 if path.endswith(("/prompts", "/system-prompts")) else 4096)
            if request.content_length is None or request.content_length > maximum:
                raise web.HTTPRequestEntityTooLarge(max_size=maximum, actual_size=request.content_length or 0)
            try:
                values = await request.json()
            except (ValueError, UnicodeError):
                raise web.HTTPBadRequest() from None
            if not isinstance(values, dict):
                raise web.HTTPBadRequest()
        if path == "/challenge" and method == "POST":
            result = self._challenge(values)
        elif path == "/session" and method == "POST":
            result = self._session(values)
        elif path == "/session" and method == "DELETE":
            with self.lock:
                self.sessions.pop(token, None)
                if self.bridge is not None:
                    self.bridge.microphoneLease(token, False)
                self.chat_sessions = {key: value for key, value in self.chat_sessions.items() if value[0] != token}
            result = {"closed": True}
        elif method == "POST" and path == "/microphone-lease":
            if values:
                raise web.HTTPBadRequest()
            with self.lock:
                if not self.valid_session(token):
                    raise web.HTTPUnauthorized()
                if self.sessions[token][0] == self.identity:
                    raise web.HTTPConflict()
                self.bridge.microphoneLease(token, True)
            result = {"held": True}
        elif method == "POST" and (match := re.fullmatch(r"/agents/(AMI-[a-fA-F0-9-]{36})/web-session", path)):
            if values:
                raise web.HTTPBadRequest()
            result = self._open_chat(token, match[1])
        else:
            try:
                result = await asyncio.to_thread(self._operation, method, path, values, request.query)
            except KeyError:
                raise web.HTTPNotFound() from None
            except ValueError:
                raise web.HTTPBadRequest() from None
            except RuntimeError:
                raise web.HTTPConflict() from None
        return web.json_response(result, headers={"Cache-Control": "no-store"})

    def _operation(self, method, path, values, query):
        from aiohttp import web
        import start_gateway as gateway

        if method == "GET" and path == "/agents":
            return {"device_id": self.identity, "agents": json.loads(gateway.list_agent_profiles(self.data_dir))}
        if method == "POST" and path == "/agents":
            name = values.get("name")
            if values.keys() != {"name"} or not isinstance(name, str) or not name.strip() or len(name) > 120:
                raise ValueError("Invalid assistant name")
            return {"id": gateway.create_agent_profile(self.data_dir, name.strip())}
        target = re.fullmatch(r"/agents/(AMI-[a-fA-F0-9-]{36})", path)
        if target and method == "DELETE":
            if not self.bridge.deleteProfile(target[1]):
                raise RuntimeError("Could not remove assistant")
            return {"deleted": target[1]}
        match = re.fullmatch(
            r"/agents/(AMI-[a-fA-F0-9-]{36})/(personalization|activate|avatar|voice|approval-count|prompts|system-prompts|models|permissions|context)",
            path,
        )
        if not match:
            raise web.HTTPNotFound()
        agent_id, action = match.groups()
        if action == "personalization" and method in {"GET", "PATCH"}:
            return gateway.remote_agent_personalization(
                self.data_dir, agent_id, values if method == "PATCH" else None, self.language_fields,
            )
        if action == "approval-count" and method == "GET":
            from mail_actions import pending_ids
            return {"count": len(pending_ids(agent_id))}
        if action == "avatar" and method in {"GET", "PATCH"}:
            return self._avatar(gateway, agent_id, values if method == "PATCH" else None)
        if action == "activate" and method == "POST" and not values:
            if not self.switch_profile(agent_id):
                raise RuntimeError("Could not activate assistant")
            return {"active": agent_id}
        return gateway.remote_agent_operations(self.data_dir, agent_id, action, method, values, query, self.bridge)

    def _avatar(self, gateway, agent_id, changes):
        from agent_profile import edit_profile
        from agent_profiles import entries, profile_database

        with gateway._gateway_lock:
            _, _, initial = entries(self.data_dir)[agent_id]
            database = profile_database(self.data_dir, agent_id, initial)
            if changes is None:
                profile = edit_profile(database, "read", {}, "keep", None)
            else:
                encoded = changes.get("webp")
                if changes.keys() != {"webp"} or (encoded is not None and not isinstance(encoded, str)):
                    raise ValueError("Invalid avatar")
                avatar = base64.b64decode(encoded, validate=True) if encoded is not None else None
                profile = edit_profile(database, "save", {}, "replace" if avatar is not None else "remove", avatar)
            avatar = profile.get("agent_avatar")
            return {"webp": base64.b64encode(avatar).decode() if avatar else None}


_management = None


def initialize(data_dir, trust_file, identity, bridge):
    global _management
    if _management is None:
        _management = RemoteManagement(data_dir, trust_file, identity, bridge.switchProfile, bridge.languageFields, bridge)


def current():
    return _management


def local_pairing_code():
    return _management.local_pairing_code()


def local_devices():
    return _management.local_devices()


def local_revoke(device_id):
    _management.local_revoke(device_id)
