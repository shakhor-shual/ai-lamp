"""Authenticated encrypted stream for the SQLite-only Android handoff."""

import base64
import hashlib
import json
import re
import secrets
import socket
import struct
import subprocess
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path
import tempfile
import ssl

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


UPGRADE = "ailamp-db-sync"
SIGNING_PROTOCOL = "ailamp-transfer-v1"
ARCHIVE_PATH = "/bundle-secure"
RESTORE_PATH = "/bundle-restore"
CHUNK = 65536


def certificate_proof(nonce, fingerprint):
    return hashlib.sha256(f"{UPGRADE}:{nonce}:{fingerprint}".encode()).hexdigest()[:48]


@contextmanager
def server_tls():
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "AI-Lamp database migration")])
    now = datetime.now(timezone.utc)
    certificate = (
        x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=1)).not_valid_after(now + timedelta(minutes=10))
        .sign(key, hashes.SHA256())
    )
    fingerprint = certificate.fingerprint(hashes.SHA256()).hex()
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "tls.pem"
        path.write_bytes(certificate.public_bytes(serialization.Encoding.PEM) + key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption(),
        ))
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(path)
    yield context, fingerprint


def client_tls(connection, fingerprint):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    secure = context.wrap_socket(connection)
    if hashlib.sha256(secure.getpeercert(binary_form=True)).hexdigest() != fingerprint:
        secure.close()
        raise ValueError("Database transfer TLS key changed")
    return secure


@contextmanager
def upgraded_server(handler, nonce):
    handler.close_connection = True
    with server_tls() as (tls, fingerprint):
        handler.send_response_only(101)
        handler.send_header("Connection", "Upgrade")
        handler.send_header("Upgrade", UPGRADE)
        handler.send_header("X-AILamp-TLS", fingerprint)
        signer = handler.server.signer
        handler.send_header("X-AILamp-Key", str(signer.publicKey()))
        handler.send_header("X-AILamp-Proof", str(signer.signPairResponse(
            certificate_proof(nonce, fingerprint),
        )))
        handler.end_headers()
        handler.wfile.flush()
        with tls.wrap_socket(handler.connection, server_side=True) as secure:
            with secure.makefile("rb", buffering=0) as stream:
                yield secure, stream


def upgraded_client(http, path, payload, peer):
    http.request("POST", path, payload, {"Content-Type": "application/json"})
    connection = http.sock
    with connection.makefile("rb", buffering=0) as response:
        if not re.fullmatch(rb"HTTP/1\.[01] 101(?: [^\r\n]*)?\r\n", response.readline(4096)):
            raise ValueError("The peer refused encrypted transfer")
        headers = {}
        for _ in range(32):
            line = response.readline(4096)
            if line == b"\r\n":
                break
            name, value = line.decode("ascii").split(":", 1)
            headers[name.lower()] = value.strip()
        else:
            raise ValueError("Invalid encrypted transfer response")
    public = base64.b64decode(headers["x-ailamp-key"], validate=True)
    if hashlib.sha256(public).hexdigest() != peer or headers["upgrade"] != UPGRADE:
        raise ValueError("The pairing identity changed")
    fingerprint = headers["x-ailamp-tls"]
    proof = certificate_proof(json.loads(payload)["nonce"], fingerprint)
    key = serialization.load_der_public_key(public)
    key.verify(base64.b64decode(headers["x-ailamp-proof"], validate=True),
               f"{SIGNING_PROTOCOL}:pair-response:{proof}".encode(), ec.ECDSA(hashes.SHA256()))
    connection.settimeout(35)
    return client_tls(connection, fingerprint)


def authenticate_client(secure, stream, peer_key, **capabilities):
    challenge = secrets.token_hex(24)
    send_json(secure, {"challenge": challenge, **capabilities})
    incoming = read_json(stream)
    peer_key.verify(base64.b64decode(incoming["proof"], validate=True),
                    f"{SIGNING_PROTOCOL}:pair-response:{challenge}".encode(), ec.ECDSA(hashes.SHA256()))
    return incoming


def download_archive(http, payload, peer, signer, target, progress, check, set_socket=lambda _socket: None):
    import shutil

    try:
        with upgraded_client(http, ARCHIVE_PATH, payload, peer) as secure:
            set_socket(secure)
            secure.settimeout(240)
            with secure.makefile("rb", buffering=0) as stream:
                challenge = read_json(stream)["challenge"]
                if not re.fullmatch(r"[a-f0-9]{48}", challenge):
                    raise ValueError("Invalid archive transfer challenge")
                send_json(secure, {"proof": str(signer.signPairResponse(challenge))})
                size = read_json(stream).get("archive_bytes")
                if type(size) is not int or not 1 <= size <= min(16 * 1024**3, shutil.disk_usage(target.parent).free):
                    raise ValueError("Transfer unavailable or archive size invalid")
                received, previous = 0, -1
                with target.open("wb") as file:
                    while received < size:
                        check()
                        block = _receive(stream)
                        if not block or len(block) > size - received:
                            raise ValueError("Incomplete encrypted archive")
                        file.write(block)
                        received += len(block)
                        percent = received * 100 // size
                        if percent != previous:
                            progress(percent)
                            previous = percent
                check()
    finally:
        set_socket(None)
        http.close()


def receive_archive(local_ip, address, port, payload, peer, signer, target, reporter):
    from http.client import HTTPConnection

    def check():
        if not reporter.canContinue():
            raise OSError("Wi-Fi changed or transfer canceled")

    http = HTTPConnection(address, int(port), timeout=12, source_address=(local_ip, 0))
    download_archive(http, payload, peer, signer, Path(target), reporter.updateProgress, check)


def upload_archive(local_ip, address, port, payload, peer, signer, path, password, reporter):
    from http.client import HTTPConnection

    http = HTTPConnection(address, int(port), timeout=12, source_address=(local_ip, 0))
    archive = Path(path)
    try:
        with upgraded_client(http, RESTORE_PATH, payload, peer) as secure:
            secure.settimeout(240)
            with secure.makefile("rb", buffering=0) as stream:
                challenge = read_json(stream)["challenge"]
                if not re.fullmatch(r"[a-f0-9]{48}", challenge):
                    raise ValueError("Invalid archive transfer challenge")
                send_json(secure, {"proof": str(signer.signPairResponse(challenge))})
                size = archive.stat().st_size
                send_json(secure, {"archive_bytes": size, "password": password})
                sent = 0
                with archive.open("rb") as source:
                    while block := source.read(CHUNK):
                        if not reporter.canContinue():
                            raise OSError("Wi-Fi changed or transfer canceled")
                        _frame(secure, block)
                        sent += len(block)
                        reporter.updateProgress(sent * 100 // size)
                result = read_json(stream)
                status = result.get("status")
                if status not in {"restored", "added", "exists", "decryption_failed"}:
                    raise ValueError("Remote archive was not restored")
                return status
    finally:
        http.close()


def _read(stream, size):
    data = bytearray()
    while len(data) < size:
        block = stream.read(size - len(data))
        if not block:
            raise EOFError("Incomplete database transfer")
        data.extend(block)
    return bytes(data)


def _frame(connection, data):
    connection.sendall(struct.pack("!I", len(data)) + data)


def _receive(stream):
    size, = struct.unpack("!I", _read(stream, 4))
    if size > CHUNK:
        raise ValueError("Invalid database transfer frame")
    return _read(stream, size)


def send_json(connection, data):
    _frame(connection, json.dumps(data).encode())


def read_json(stream):
    return json.loads(_receive(stream))


def send_file(connection, path):
    with path.open("rb") as source:
        while block := source.read(CHUNK):
            _frame(connection, block)


def receive_file(stream, path, size):
    with path.open("xb") as target:
        remaining = size
        while remaining:
            block = _receive(stream)
            if not block or len(block) > remaining:
                raise ValueError("Incomplete file transfer")
            target.write(block)
            remaining -= len(block)


def send_database(connection, path):
    send_json(connection, {"database_bytes": path.stat().st_size})
    send_file(connection, path)


def receive_database(stream, path, max_bytes):
    limit = read_json(stream)["database_bytes"]
    if type(limit) is not int or not 1 <= limit <= max_bytes:
        raise ValueError("Invalid database size")
    receive_file(stream, path, limit)



def run_rsync(connection, stream, executable, path, *, origin):
    """Relay stdio protocol frames. Empty frames delimit it from the receipt."""
    import select

    relay, child = socket.socketpair()
    args = [str(executable), "--origin", str(path), "replica"] if origin else [
        str(executable), "--replica", "origin", str(path),
    ]
    with relay, child:
        with subprocess.Popen(args, stdin=child, stdout=child) as process:
            child.close()
            try:
                local_open = remote_open = True
                while local_open or remote_open:
                    sockets = ([relay] if local_open else []) + ([connection] if remote_open else [])
                    if remote_open and connection.pending():
                        ready = [connection]
                    else:
                        ready, _, _ = select.select(sockets, [], [], 30)
                    if not ready:
                        raise TimeoutError("SQLite transfer stalled")
                    if relay in ready:
                        block = relay.recv(CHUNK)
                        _frame(connection, block)
                        local_open = bool(block)
                    if connection in ready:
                        block = _receive(stream)
                        if block:
                            try:
                                relay.sendall(block)
                            except BrokenPipeError:
                                # The child may exit on a failed SQLite operation
                                # before the peer sends its end-of-stream frame.
                                pass
                        else:
                            relay.shutdown(socket.SHUT_WR)
                            remote_open = False
                return process.wait(timeout=5) == 0
            finally:
                if process.poll() is None:
                    process.kill()
