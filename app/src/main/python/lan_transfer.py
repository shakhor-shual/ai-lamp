"""Opt-in, local-network transport for the existing AI-Lamp agent bundle."""

import base64
import hashlib
import ipaddress
import json
import re
import secrets
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import agent_sync_wire as wire

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

PROTOCOL = "ailamp-transfer-v1"
_server = None
_lifecycle = threading.Lock()
_export_lock = threading.Lock()


def _save_trust(server):
    _save_json(server.trust_path, server.trusted)


def _save_json(path, data):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(data), encoding="utf-8")
    temporary.replace(path)


class TransferHandler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(12)

    def log_message(self, *_):
        pass

    def _json(self, code, payload):
        data = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _input(self):
        size = int(self.headers.get("Content-Length", "0"))
        if not 0 < size <= 4096:
            raise ValueError("Invalid request length")
        payload = json.loads(self.rfile.read(size))
        if not isinstance(payload, dict):
            raise ValueError("Invalid request")
        return payload

    def do_GET(self):
        server = self.server
        if self.path == "/info":
            self._json(200, {"protocol": PROTOCOL, "name": server.name if server.allow_pairing else "AI-Lamp",
                             "id": server.identity})
        elif self.path == "/challenge":
            with server.state:
                now = time.monotonic()
                server.challenges = {k: v for k, v in server.challenges.items() if v[1] > now}
                if len(server.challenges) >= 128:
                    self._json(429, {"status": "busy"})
                    return
                nonce = secrets.token_hex(24)
                server.challenges[nonce] = (self.client_address[0], now + 30)
            self._json(200, {"nonce": nonce})
        else:
            self._json(404, {"status": "unknown"})

    def do_POST(self):
        server = self.server
        try:
            if self.path not in ("/pair", "/unpair", "/family", wire.ARCHIVE_PATH, wire.RESTORE_PATH, "/sqlite-sync", "/agent-match", "/offer", "/offer-status", "/offer-cancel"):
                self._json(404, {"status": "unknown"})
                return
            data = self._input()
            public = base64.b64decode(data["key"], validate=True)
            key = serialization.load_der_public_key(public)
            if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
                raise ValueError("Invalid key")
            nonce = data["nonce"]
            with server.state:
                challenge = server.challenges.pop(nonce, None)
            if (not challenge or challenge[0] != self.client_address[0]
                    or challenge[1] <= time.monotonic()):
                self._json(403, {"status": "challenge"})
                return
            request_id = data.get("request", "")
            if self.path in ("/offer", "/offer-status", "/offer-cancel"):
                if not re.fullmatch(r"[a-f0-9]{32}", request_id):
                    raise ValueError("Invalid transfer identifier")
            if self.path == wire.RESTORE_PATH or (self.path == wire.ARCHIVE_PATH and request_id):
                from remote_catalog import checked_agent_id

                if self.path != wire.RESTORE_PATH or request_id != "new":
                    checked_agent_id(request_id)
            if self.path == "/unpair" and request_id != server.identity:
                raise ValueError("Invalid unpair target")
            message = f"{PROTOCOL}:{self.path}:{nonce}"
            if request_id:
                message += f":{request_id}"
            key.verify(base64.b64decode(data["signature"], validate=True),
                       message.encode(), ec.ECDSA(hashes.SHA256()))
        except (ValueError, KeyError, TypeError, InvalidSignature):
            self._json(400, {"status": "invalid"})
            return
        identity = hashlib.sha256(public).hexdigest()
        with server.state:
            trusted = identity in server.trusted
            rejected = identity in server.blocked or server.rejected.get(identity, 0) > time.monotonic()
            if self.path == "/pair" and not trusted and not server.allow_pairing:
                rejected = True
            if self.path == "/pair" and not trusted and not rejected:
                now = time.monotonic()
                server.pending = {k: v for k, v in server.pending.items() if v["expires"] > now}
                if identity not in server.pending and len(server.pending) < 12:
                    server.pending[identity] = {
                        "id": identity, "name": str(data.get("name", ""))[:80],
                        "address": self.client_address[0], "expires": now + 120,
                    }
        if self.path == wire.RESTORE_PATH or (self.path == wire.ARCHIVE_PATH and request_id):
            from remote_management import local_trusts

            trusted = not rejected and local_trusts(identity)
        if self.path == "/pair":
            code = 200 if trusted else 403 if rejected else 202
            result = {"status": {200: "trusted", 403: "rejected", 202: "pending"}[code]}
            if trusted:
                result["key"] = str(server.signer.publicKey())
                result["proof"] = str(server.signer.signPairResponse(nonce))
            self._json(code, result)
        elif self.path == "/unpair":
            with server.state:
                _remove_peer(server, identity)
            self._json(200, {
                "key": str(server.signer.publicKey()),
                "proof": str(server.signer.signPairResponse(nonce)),
            })
        elif not trusted:
            self._json(403, {"status": "unpaired"})
        elif self.path == "/family":
            from user_family import family_reply
            try:
                owner, created = request_id.split(":")
                result = family_reply(server.data_dir,
                                      {"user_uuid": owner, "user_created_at": int(created)}, nonce, server.signer)
            except (ValueError, TypeError):
                self._json(400, {"status": "invalid"})
                return
            self._json(200, result)
        elif self.path in ("/offer", "/offer-status", "/offer-cancel"):
            self._offer(identity, request_id)
        elif self.path == "/agent-match":
            from agent_sync_android import current_agent, current_owner, runtime_role
            from remote_catalog import checked_agent_id

            try:
                requested_agent = checked_agent_id(request_id) if request_id else None
                local_agent = current_agent() if server.sqlite_rsync is not None else None
            except (ValueError, OSError):
                self._json(400, {"status": "invalid"})
                return
            mode = "sync" if local_agent is not None and local_agent == requested_agent else "archive"
            proof = hashlib.sha256(f"agent-match:{nonce}:{mode}".encode()).hexdigest()[:48]
            result = {
                "mode": mode, "key": str(server.signer.publicKey()),
                "proof": str(server.signer.signPairResponse(proof)),
            }
            if mode == "sync":
                role = runtime_role(server.data_dir, server.identity)
                if role is not None:
                    token = hashlib.sha256(f"agent-role:{nonce}:{requested_agent}:{role}".encode()).hexdigest()[:48]
                    result.update(role=role, role_proof=str(server.signer.signPairResponse(token)))
            if mode == "archive" and local_agent is not None:
                owner, epoch = current_owner(server.data_dir, local_agent) or (server.identity, 1)
                if owner == server.identity:
                    token = hashlib.sha256(f"agent-bootstrap:{nonce}:{local_agent}:{epoch}".encode()).hexdigest()[:48]
                    result.update(agent=local_agent, epoch=epoch, bootstrap_proof=str(server.signer.signPairResponse(token)))
            self._json(200, result)
        elif self.path == "/sqlite-sync":
            from agent_sync_android import serve

            if not _export_lock.acquire(blocking=False):
                self._json(409, {"status": "busy"})
                return
            try:
                self.server.signer.setSending(True)
                serve(self, identity, nonce, key)
            except Exception as error:
                print(f"LAN database handoff failed ({type(error).__name__})", flush=True)
            finally:
                try:
                    self.server.signer.setSending(False)
                finally:
                    _export_lock.release()
        elif self.path == wire.RESTORE_PATH:
            self._receive_bundle(nonce, key, request_id, identity)
        else:
            self._stream_bundle(nonce, key, request_id or None)

    def _offer(self, identity, request_id):
        server = self.server
        with server.state:
            now = time.monotonic()
            server.offers = {k: v for k, v in server.offers.items() if v["expires"] > now}
            entry = server.offers.get(request_id)
            if entry is None and self.path == "/offer" and len(server.offers) < 12:
                peer = server.trusted[identity]
                name = peer if isinstance(peer, str) else peer["name"]
                entry = {"id": request_id, "peer": identity, "name": name, "address": self.client_address[0],
                         "status": "pending", "expires": now + 120}
                server.offers[request_id] = entry
            if (entry and entry["peer"] == identity and entry["status"] == "pending"
                    and self.path == "/offer-cancel"):
                entry["status"] = "rejected"
            result = entry["status"] if entry and entry["peer"] == identity else "unknown"
        self._json(200, {"status": result})

    def _receive_bundle(self, nonce, peer_key, profile_id, identity):
        import shutil

        from start_gateway import import_agent
        from remote_management import local_trusts

        if not _export_lock.acquire(blocking=False):
            self._json(409, {"status": "busy"})
            return
        try:
            server = self.server
            with wire.upgraded_server(self, nonce) as (secure, stream):
                wire.authenticate_client(secure, stream, peer_key)
                secure.settimeout(35)
                header = wire.read_json(stream)
                size, password = header.get("archive_bytes"), header.get("password")
                with tempfile.TemporaryDirectory(prefix="lan-restore-", dir=server.cache_dir) as directory:
                    if (type(size) is not int or not 1 <= size <= min(16 * 1024**3, shutil.disk_usage(directory).free)
                            or (password is not None and (not isinstance(password, str) or len(password) > 1024))):
                        raise ValueError("Invalid restore archive")
                    archive = Path(directory) / "profile.bundle"
                    wire.receive_file(stream, archive, size)
                    if server.closed.is_set() or not local_trusts(identity):
                        raise PermissionError("Assistant restore access was revoked")
                    adding = profile_id == "new"
                    result = import_agent(server.data_dir, str(archive), password=password,
                                          codec=server.credential_codec, add_profile=adding,
                                          target_profile=None if adding else profile_id)
                    status = json.loads(result)["status"] if adding else ("restored" if result else "rejected")
                    wire.send_json(secure, {"status": status})
        except Exception as error:
            print(f"Encrypted LAN restore failed ({type(error).__name__})", flush=True)
        finally:
            _export_lock.release()

    def _stream_bundle(self, nonce, peer_key, profile_id):
        if not _export_lock.acquire(blocking=False):
            self._json(409, {"status": "busy"})
            return
        try:
            server = self.server
            with wire.upgraded_server(self, nonce) as (secure, stream):
                wire.authenticate_client(secure, stream, peer_key)
                secure.settimeout(35)
                server.signer.setSending(True)
                with tempfile.TemporaryDirectory(prefix="lan-agent-", dir=server.cache_dir) as directory:
                    archive = Path(directory) / "agent.zip"
                    if server.bundle_exporter is None:
                        from start_gateway import export_agent

                        export_agent(server.data_dir, str(archive), include_ssh=True,
                                     codec=server.credential_codec, drain=True, profile_id=profile_id)
                    elif profile_id is None:
                        server.bundle_exporter(archive)
                    else:
                        raise ValueError("Named assistant export is unavailable")
                    if server.closed.is_set():
                        return
                    wire.send_json(secure, {"archive_bytes": archive.stat().st_size})
                    wire.send_file(secure, archive)
        except Exception as error:
            print(f"Encrypted LAN archive failed ({type(error).__name__})", flush=True)
        finally:
            try:
                self.server.signer.setSending(False)
            finally:
                _export_lock.release()


class TransferServer(ThreadingHTTPServer):
    daemon_threads = True

    def verify_request(self, request, client_address):
        local = ipaddress.ip_address(request.getsockname()[0])
        remote = ipaddress.ip_address(client_address[0])
        return not self.closed.is_set() and any(
            local == address and remote in subnet for address, subnet in self.bindings
        )


def _bindings(values):
    result = []
    for address, prefix in values:
        address = ipaddress.IPv4Address(str(address))
        if address.is_unspecified or address.is_multicast:
            raise ValueError("Invalid transfer interface")
        result.append((address, ipaddress.ip_network(f"{address}/{int(prefix)}", strict=False)))
    return tuple(result)


def update_bindings(values):
    bindings = _bindings(values)
    with _lifecycle:
        if _server is not None:
            _server.bindings = bindings


def update_bindings_json(values):
    update_bindings(json.loads(values))


def start_interfaces(data_dir, cache_dir, values, port, name, identity, signer, credential_codec,
                     sqlite_rsync, allow_pairing):
    return start(data_dir, cache_dir, "0.0.0.0", 0, port, name, identity, signer,
                 credential_codec, sqlite_rsync, allow_pairing, bindings=json.loads(values))


def start(data_dir, cache_dir, ip, prefix, port, name, identity, signer, credential_codec=None,
          sqlite_rsync=None, allow_pairing=True, *, bundle_exporter=None, trust_path=None, bindings=None):
    if type(port) is not int or not 1024 <= port <= 65535:
        raise ValueError("Invalid LAN transfer port")
    global _server
    with _lifecycle:
        if _server is not None:
            return False
        server = TransferServer((ip, port), TransferHandler, bind_and_activate=False)
        try:
            server.bindings = _bindings(bindings if bindings is not None else [(ip, prefix)])
            server.state = threading.Lock()
            server.closed = threading.Event()
            server.name = name
            server.data_dir = data_dir
            server.cache_dir = cache_dir
            server.trust_path = (Path(trust_path) if trust_path is not None else
                                 Path(data_dir).parent / "no_backup" / "lan-transfer-peers.json")
            server.bundle_exporter = bundle_exporter
            server.allow_pairing = allow_pairing
            server.sqlite_rsync = Path(str(sqlite_rsync)) if sqlite_rsync else None
            server.trust_path.parent.mkdir(exist_ok=True)
            if not re.fullmatch(r"[a-f0-9]{64}", identity):
                raise ValueError("Invalid local identity")
            server.identity = identity
            server.signer = signer
            server.credential_codec = credential_codec
            server.trusted = json.loads(server.trust_path.read_text()) if server.trust_path.is_file() else {}
            server.pending = {}
            server.offers = {}
            server.blocked_path = server.trust_path.with_name("lan-transfer-blocked.json")
            server.blocked = set(json.loads(server.blocked_path.read_text())) if server.blocked_path.is_file() else set()
            server.rejected = {}
            server.challenges = {}
            server.server_bind()
            server.server_activate()
        except Exception:
            server.server_close()
            raise
        _server = server
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.2}, daemon=True).start()
        return True


def pending():
    with _lifecycle:
        server = _server
        if server is None:
            return "[]"
        with server.state:
            return json.dumps([v for v in server.pending.values() if v["expires"] > time.monotonic()])


def set_pairing_allowed(allowed):
    if (server := _server) is not None:
        with server.state:
            server.allow_pairing = bool(allowed)
            if not allowed:
                server.pending.clear()


def status():
    with _lifecycle:
        server = _server
        if server is None:
            return "{}"
        with server.state:
            return json.dumps({
                "pending": [row for row in server.pending.values() if row["expires"] > time.monotonic()],
                "trusted": [
                    {"id": identity, **(peer if isinstance(peer, dict) else {"name": peer})}
                    for identity, peer in server.trusted.items()
                ],
                "offers": [row for row in server.offers.values()
                           if row["expires"] > time.monotonic() and row["status"] == "pending"],
            })


def decide(identity, allowed, block=False):
    with _lifecycle:
        server = _server
        if server is None:
            return False
        with server.state:
            entry = server.pending.pop(identity, None)
            if not server.allow_pairing or not entry or entry["expires"] <= time.monotonic():
                return False
            if block:
                blocked = server.blocked | {identity}
                _save_json(server.blocked_path, sorted(blocked))
                server.blocked = blocked
            elif allowed:
                server.trusted[identity] = {"name": entry["name"], "address": entry["address"]}
                _save_trust(server)
            else:
                now = time.monotonic()
                server.rejected = {k: v for k, v in server.rejected.items() if v > now}
                server.rejected[identity] = now + 120
            return True


def remember(identity, name, address):
    if not re.fullmatch(r"[a-f0-9]{64}", identity):
        return False
    with _lifecycle:
        if _server is None or identity == _server.identity:
            return False
        with _server.state:
            if identity in _server.blocked:
                return False
            _server.trusted[identity] = {"name": name[:80], "address": address}
            _save_trust(_server)
            return True


def update_peer_address(identity, address):
    """Update a discovery hint without granting or restoring trust."""
    with _lifecycle:
        if _server is None:
            return False
        with _server.state:
            entry = _server.trusted.get(identity)
            if entry is None:
                return False
            if isinstance(entry, dict) and entry.get("address") == address:
                return True
            record = entry if isinstance(entry, dict) else {"name": entry}
            updated = {**_server.trusted, identity: {**record, "address": address}}
            _save_json(_server.trust_path, updated)
            _server.trusted = updated
            return True


def _remove_peer(server, identity):
    if identity in server.trusted:
        remaining = dict(server.trusted)
        del remaining[identity]
        _save_json(server.trust_path, remaining)
        server.trusted = remaining
    server.pending.pop(identity, None)
    for request in server.offers.values():
        if request["peer"] == identity and request["status"] == "pending":
            request["status"] = "rejected"


def forget(data_dir, identity, *, trust_path=None):
    with _lifecycle:
        if _server is None:
            path = (Path(trust_path) if trust_path is not None else
                    Path(data_dir).parent / "no_backup" / "lan-transfer-peers.json")
            if not path.exists():
                return True
            records = json.loads(path.read_text())
            records.pop(identity, None)
            temporary = path.with_suffix(".tmp")
            temporary.write_text(json.dumps(records), encoding="utf-8")
            temporary.replace(path)
        else:
            with _server.state:
                _remove_peer(_server, identity)
        return True


def offer_state(request_id, state):
    with _lifecycle:
        if _server is None:
            return False
        with _server.state:
            entry = _server.offers.get(request_id)
            if not entry or entry["expires"] <= time.monotonic() or entry["peer"] not in _server.trusted:
                return False
            if ((entry["status"] == "pending" and state in ("rejected", "accepted"))
                    or (entry["status"] == "accepted" and state in ("done", "failed"))):
                entry.update(status=state, expires=time.monotonic() + (420 if state == "accepted" else 60))
                return True
            return False


def stop():
    global _server
    with _lifecycle:
        server = _server
        if server is not None:
            server.closed.set()
            server.shutdown()
            server.server_close()
            _server = None
