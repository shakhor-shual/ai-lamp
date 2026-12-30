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
        from group_membership import GroupMembership

        self.membership = GroupMembership(Path(trust_file), identity, bridge)
        self.identity = identity
        self.switch_profile = switch_profile
        self.language_fields = language_fields
        self.bridge = bridge
        self.lock = RLock()
        self.profile_transfers = {}
        self.code = None
        self.challenges = {}
        self.sessions = {}
        self.chat_sessions = {}

    def _devices(self):
        return self.membership.members()

    def _clear_sessions(self, excluded):
        for token, (owner, _) in list(self.sessions.items()):
            if owner in excluded:
                del self.sessions[token]
                if self.bridge is not None:
                    self.bridge.microphoneLease(token, False)
        self.chat_sessions = {key: value for key, value in self.chat_sessions.items() if value[0] in self.sessions}

    def local_admit(self, identity, key, name):
        with self.lock:
            self.membership.set(identity, key, name)

    def local_leave(self, issuer):
        with self.lock:
            if issuer not in self._devices():
                return
            self.membership.leave()
            self._clear_sessions({owner for owner, _ in self.sessions.values()})

    def membership_snapshot(self):
        with self.lock:
            return {"group": str(self.bridge.localGroupId()), "events": self.membership.snapshot()}

    def merge_membership(self, entries):
        with self.lock:
            excluded = self.membership.merge(entries)
            self._clear_sessions(excluded if self.identity not in excluded else
                                 {owner for owner, _ in self.sessions.values()})
        if excluded:
            self.bridge.membershipRemoved(json.dumps(sorted(excluded)))
        return excluded

    def local_pairing_code(self):
        with self.lock:
            value = f"{secrets.randbelow(1_000_000):06d}"
            self.code = (value, time.monotonic() + 300, 5)
            return value

    def local_devices(self):
        with self.lock:
            return json.dumps([{"id": identity, "name": item["name"]}
                               for identity, item in self._devices().items()], ensure_ascii=False)

    def trusts(self, device_id):
        with self.lock:
            return device_id in self._devices()

    def local_revoke(self, device_id):
        with self.lock:
            self.membership.set(device_id, removed=True)
            self._clear_sessions({device_id})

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
            result = {"nonce": nonce, "device_id": self.identity, "domain": DOMAIN}
            if values.get("prove_server") is True:
                result["key"] = str(self.bridge.publicKey())
                result["proof"] = str(self.bridge.signPairResponse(nonce))
                if self.membership.excluded(device_id):
                    from group_membership import exclusion_nonce

                    event = self.membership.read()["events"][device_id]
                    result["exclusion"] = event
                    result["exclusion_proof"] = str(self.bridge.signPairResponse(exclusion_nonce(nonce, device_id)))
            return result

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
                self.membership.set(device_id, key, name.strip())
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

    def _receive_presence(self, token, address, values):
        from aiohttp import web
        from remote_catalog import checked_agent_id

        agents = values.get("agents")
        port = values.get("archive_port")
        if (set(values) != {"agents", "archive_port"} or not isinstance(agents, list)
                or len(agents) > 256 or type(port) is not int or (port != 0 and not 1024 <= port <= 65535)):
            raise web.HTTPBadRequest()
        ids = set()
        for agent in agents:
            if (not isinstance(agent, dict) or set(agent) != {"id", "name", "active", "running"}
                    or not isinstance(agent["name"], (str, type(None)))
                    or len(agent["name"] or "") > 120 or type(agent["active"]) is not bool
                    or type(agent["running"]) is not bool or agent["running"] and not agent["active"]):
                raise web.HTTPBadRequest()
            try:
                identity = checked_agent_id(agent["id"])
            except (TypeError, ValueError):
                raise web.HTTPBadRequest() from None
            if identity in ids:
                raise web.HTTPBadRequest()
            ids.add(identity)
        with self.lock:
            if not self.valid_session(token):
                raise web.HTTPUnauthorized()
            device_id = self.sessions[token][0]
            if device_id == self.identity:
                raise web.HTTPConflict()
            name = self._devices()[device_id]["name"]
        self.bridge.receivePresence(device_id, name, address, json.dumps(values, ensure_ascii=False))
        return self._operation("GET", "/agents", {}, {})

    async def handle(self, request):
        import asyncio
        from aiohttp import web

        method = request.method
        path = request.path[len(ROOT):]
        if method not in {"GET", "POST", "PATCH", "DELETE"}:
            raise web.HTTPMethodNotAllowed(method, ["GET", "POST", "PATCH", "DELETE"])
        if method == "GET" and path == "/discovery":
            from user_family import reconcile

            def roster():
                family = reconcile(self.data_dir)
                agents = self._agent_roster()
                return {"device_id": self.identity, "device_name": str(self.bridge.discoveryName())[:80],
                        "family_uuid": family["user_uuid"], "agents": agents}

            return web.json_response(await asyncio.to_thread(roster), headers={"Cache-Control": "no-store"})
        handshake = method == "POST" and path in {"/challenge", "/session"}
        token = None if handshake else self._authorize(request)
        values = {}
        if method in {"POST", "PATCH"}:
            if request.content_type != "application/json" or request.headers.get("Content-Encoding"):
                raise web.HTTPUnsupportedMediaType()
            maximum = (360 * 1024 if path.endswith("/avatar")
                       else 192 * 1024 if path in {"/presence", "/membership"}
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
        elif method == "POST" and path == "/presence":
            result = await asyncio.to_thread(self._receive_presence, token, request.remote, values)
        elif method == "POST" and path in {"/wireguard/key", "/wireguard/profile"}:
            action = path.rsplit("/", 1)[1]
            expected = set() if action == "key" else {"client_key", "public_key", "endpoint", "octet", "name"}
            if set(values) != expected:
                raise web.HTTPBadRequest()

            def provision_wireguard():
                with self.lock:
                    if not self.valid_session(token):
                        raise web.HTTPUnauthorized()
                    peer = self.sessions[token][0]
                    try:
                        return json.loads(self.bridge.wireGuardPeer(peer, action, json.dumps(values)))
                    except Exception:
                        raise web.HTTPBadRequest() from None

            result = await asyncio.to_thread(provision_wireguard)
        elif method == "POST" and path == "/membership":
            if set(values) != {"group", "events"}:
                raise web.HTTPBadRequest()
            def exchange_membership():
                if not self.valid_session(token):
                    raise web.HTTPUnauthorized()
                local = self.membership_snapshot()
                if values["group"] != local["group"]:
                    raise web.HTTPConflict()
                try:
                    self.merge_membership(values["events"])
                except (ValueError, TypeError):
                    raise web.HTTPBadRequest() from None
                return self.membership_snapshot()
            result = await asyncio.to_thread(exchange_membership)
        elif method == "POST" and path == "/family":
            from user_family import family_reply, proof_challenge
            from cryptography.exceptions import InvalidSignature
            from cryptography.hazmat.primitives import hashes, serialization
            from cryptography.hazmat.primitives.asymmetric import ec

            nonce, proof = values.get("nonce"), values.get("proof")
            if (set(values) != {"family", "nonce", "proof"} or not isinstance(nonce, str)
                    or not re.fullmatch(r"[a-f0-9]{48}", nonce) or not isinstance(proof, str) or len(proof) > 160):
                raise web.HTTPBadRequest()
            with self.lock:
                if not self.valid_session(token):
                    raise web.HTTPUnauthorized()
                device = self._devices()[self.sessions[token][0]]
                try:
                    challenge = proof_challenge(values["family"], nonce, "request")
                    key = serialization.load_der_public_key(base64.b64decode(device["key"], validate=True))
                    key.verify(base64.b64decode(proof, validate=True),
                               f"ailamp-transfer-v1:pair-response:{challenge}".encode(), ec.ECDSA(hashes.SHA256()))
                except (ValueError, TypeError, binascii.Error, InvalidSignature):
                    raise web.HTTPForbidden() from None
            result = await asyncio.to_thread(family_reply, self.data_dir, values["family"], nonce, self.bridge)
            # A PIN may have joined installations whose group IDs differed.
            with self.lock:
                if self.valid_session(token):
                    device_id = self.sessions[token][0]
                    self.membership.set(device_id, device["key"], device["name"])

        elif method in {"POST", "DELETE"} and path == "/microphone-lease":
            if values:
                raise web.HTTPBadRequest()
            with self.lock:
                if not self.valid_session(token):
                    raise web.HTTPUnauthorized()
                if self.sessions[token][0] == self.identity:
                    raise web.HTTPConflict()
                held = method == "POST"
                self.bridge.microphoneLease(token, held)
            result = {"held": held}
        elif method == "POST" and (match := re.fullmatch(r"/agents/(AMI-[a-fA-F0-9-]{36})/web-session", path)):
            if values:
                raise web.HTTPBadRequest()
            result = self._open_chat(token, match[1])
        elif method == "GET" and (match := re.fullmatch(r"/agents/(AMI-[a-fA-F0-9-]{36})/transfer-progress", path)):
            with self.lock:
                result = {"percent": self.profile_transfers.get((token, match[1]))}
        else:
            try:
                result = await asyncio.to_thread(self._operation, method, path, values, request.query, token)
            except KeyError:
                raise web.HTTPNotFound() from None
            except ValueError:
                raise web.HTTPBadRequest() from None
            except RuntimeError:
                raise web.HTTPConflict() from None
        return web.json_response(result, headers={"Cache-Control": "no-store"})

    def _agent_roster(self):
        from aiohttp import web
        from start_gateway import list_agent_profiles

        try:
            return json.loads(list_agent_profiles(self.data_dir, cached_during_transition=True))
        except RuntimeError as error:
            raise web.HTTPServiceUnavailable() from error

    def _operation(self, method, path, values, query, token=None):
        from aiohttp import web
        import start_gateway as gateway

        if method == "GET" and path == "/agents":
            return {"device_id": self.identity, "agents": self._agent_roster(),
                    "archive_port": int(self.bridge.archivePort())}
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
        if action == "activate" and method == "POST":
            if not values:
                switched = self.switch_profile(agent_id)
            else:
                import ipaddress

                if set(values) != {"source_id", "source_address", "archive_port"}:
                    raise ValueError("Invalid assistant source")
                source_id, address, port = (values[key] for key in ("source_id", "source_address", "archive_port"))
                if (not isinstance(source_id, str) or not DEVICE_ID.fullmatch(source_id)
                        or not isinstance(address, str) or not ipaddress.IPv4Address(address).is_private
                        or type(port) is not int or (port != 0 and not 1024 <= port <= 65535)
                        or not self.trusts(source_id)):
                    raise ValueError("Invalid or unpaired assistant source")
                transfer = (token, agent_id)
                with self.lock:
                    if transfer in self.profile_transfers:
                        raise RuntimeError("Assistant transfer is already in progress")
                    self.profile_transfers[transfer] = None

                def report(percent):
                    with self.lock:
                        self.profile_transfers[transfer] = int(percent)

                try:
                    switched = self.bridge.copyAndSwitchProfile(agent_id, source_id, address, port, report)
                finally:
                    with self.lock:
                        self.profile_transfers.pop(transfer, None)
            if not switched:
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


def local_trusts(device_id):
    return _management is not None and _management.trusts(device_id)


def local_admit(device_id, key, name):
    _management.local_admit(device_id, key, name)


def local_leave(issuer):
    _management.local_leave(issuer)


def local_membership():
    return json.dumps(_management.membership_snapshot(), ensure_ascii=False)


def local_merge_membership(payload):
    return json.dumps(sorted(_management.merge_membership(json.loads(payload))))
