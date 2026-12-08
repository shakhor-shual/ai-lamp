"""AI-Lamp LAN protocol client and Linux network integration."""

import base64
import hashlib
import ipaddress
import json
import re
import shutil
import socket
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from http.client import HTTPConnection, HTTPException
from pathlib import Path
from threading import Event
from uuid import uuid4

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

# Load the shared Android Python modules through the bundle module.
from . import bundle
import lan_transfer as server

MAX_BYTES = 16 * 1024**3


@dataclass(frozen=True)
class Network:
    profile: str
    device: str
    interface: ipaddress.IPv4Interface
    wired: bool = False

    @property
    def address(self) -> str:
        return str(self.interface.ip)

    @property
    def scan_range(self):
        return ipaddress.ip_network(
            f"{self.address}/{max(24, self.interface.network.prefixlen)}", strict=False
        )


def current_network() -> Network | None:
    if sys.platform == "win32":
        return windows_network()
    return linux_network()


def windows_network() -> Network | None:
    from PySide6.QtNetwork import QAbstractSocket, QNetworkInterface

    kind = QNetworkInterface.InterfaceType
    flag = QNetworkInterface.InterfaceFlag
    for interface_type in (kind.Ethernet, kind.Wifi):
        for adapter in QNetworkInterface.allInterfaces():
            if adapter.type() != interface_type or not adapter.flags() & flag.IsUp:
                continue
            for entry in adapter.addressEntries():
                if entry.ip().protocol() != QAbstractSocket.NetworkLayerProtocol.IPv4Protocol:
                    continue
                address = ipaddress.IPv4Interface(f"{entry.ip().toString()}/{entry.prefixLength()}")
                if address.ip.is_link_local or address.ip.is_loopback or address.ip.is_unspecified:
                    continue
                wired = interface_type == kind.Ethernet
                profile = str(adapter.index()) if wired else windows_wifi_profile(adapter.index())
                if profile:
                    return Network(profile, adapter.humanReadableName(), address, wired=wired)
    return None


def windows_wifi_profile(index: int) -> str | None:
    # Pair approval stays scoped to the connected Windows network profile.
    script = (
        "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
        f"(Get-NetConnectionProfile -InterfaceIndex {index} -ErrorAction Stop).Name"
    )
    try:
        name = subprocess.check_output(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
            encoding="utf-8-sig", timeout=10, stderr=subprocess.DEVNULL,
            creationflags=subprocess.CREATE_NO_WINDOW,
        ).strip()
    except (OSError, ValueError, subprocess.SubprocessError):
        return None
    return f"windows-wifi:{name}" if name else None


def linux_network() -> Network | None:
    try:
        active = subprocess.check_output(
            ["nmcli", "-t", "-f", "UUID,TYPE,DEVICE", "connection", "show", "--active"],
            text=True, timeout=2, stderr=subprocess.DEVNULL,
        )
        connections = [row.split(":", 2) for row in active.splitlines()]
        for kind in ("802-3-ethernet", "802-11-wireless"):
            for profile, connection_type, device in connections:
                if connection_type != kind:
                    continue
                addresses = subprocess.check_output(
                    ["ip", "-j", "-4", "address", "show", "dev", device, "scope", "global"],
                    text=True, timeout=2, stderr=subprocess.DEVNULL,
                )
                for entry in json.loads(addresses):
                    for address in entry["addr_info"]:
                        interface = ipaddress.IPv4Interface(f"{address['local']}/{address['prefixlen']}")
                        if not interface.ip.is_link_local:
                            return Network(profile, device, interface, wired=kind == "802-3-ethernet")
    except (OSError, ValueError, subprocess.SubprocessError):
        return None
    return None


@dataclass(frozen=True)
class Peer:
    address: str
    name: str
    id: str


class Identity:
    def __init__(self, path: Path):
        if not path.exists():
            key = ec.generate_private_key(ec.SECP256R1())
            bundle.write_private_file(path, key.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            ))
        self.key = serialization.load_pem_private_key(path.read_bytes(), password=None)
        self.public = self.key.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
        )
        self.id = hashlib.sha256(self.public).hexdigest()
        self.name = f"AI-Lamp · {socket.gethostname()}"[:80]
        self.sending = Event()

    def sign(self, message):
        return base64.b64encode(self.key.sign(message.encode(), ec.ECDSA(hashes.SHA256()))).decode()

    def publicKey(self):
        return base64.b64encode(self.public).decode()

    def signPairResponse(self, nonce):
        return self.sign(f"{server.PROTOCOL}:pair-response:{nonce}")

    def setSending(self, sending):
        (self.sending.set if sending else self.sending.clear)()


class Cancelled(Exception):
    pass


class Client:
    def __init__(self, network: Network, port: int, identity: Identity, cancelled: Event):
        self.network = network
        self.port = port
        self.identity = identity
        self.cancelled = cancelled
        self.download_socket = None

    def cancel(self):
        self.cancelled.set()
        active_socket = self.download_socket
        if active_socket is not None:
            try:
                active_socket.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def check(self):
        if self.cancelled.is_set():
            raise Cancelled()

    def connection(self, address: str, timeout: float):
        ip = ipaddress.IPv4Address(address)
        if ip not in self.network.scan_range or address == self.network.address:
            raise ValueError("Invalid LAN peer address")
        return HTTPConnection(address, self.port, timeout, source_address=(self.network.address, 0))

    def request(self, address, path, body=None, timeout=2):
        connection = self.connection(address, timeout)
        try:
            if body is None:
                connection.request("GET", path)
            else:
                connection.request("POST", path, json.dumps(body), {"Content-Type": "application/json"})
            response = connection.getresponse()
            content = response.read(4097)
            if len(content) > 4096:
                raise ValueError("Invalid LAN response size")
            return response.status, json.loads(content)
        finally:
            connection.close()

    def probe(self, address, timeout=0.4):
        self.check()
        try:
            status, info = self.request(address, "/info", timeout=timeout)
            if (status == 200 and info["protocol"] == server.PROTOCOL
                    and re.fullmatch(r"[a-f0-9]{64}", info["id"]) and info["id"] != self.identity.id):
                return Peer(address, str(info["name"])[:80] or address, info["id"])
        except (OSError, HTTPException, ValueError, KeyError, TypeError):
            return None
        return None

    def discover(self):
        addresses = (str(ip) for ip in self.network.scan_range.hosts() if str(ip) != self.network.address)
        with ThreadPoolExecutor(max_workers=32) as pool:
            return [peer for peer in pool.map(self.probe, addresses) if peer is not None]

    def signed(self, peer, path, request_id=""):
        status, response = self.request(peer.address, "/challenge")
        nonce = response["nonce"]
        if status != 200 or not re.fullmatch(r"[a-f0-9]{48}", nonce):
            raise ValueError("Invalid LAN challenge")
        message = f"{server.PROTOCOL}:{path}:{nonce}"
        if request_id:
            message += f":{request_id}"
        return {"nonce": nonce, "name": self.identity.name, "key": self.identity.publicKey(),
                "signature": self.identity.sign(message), "request": request_id}

    @staticmethod
    def verify(peer, nonce, data):
        public = base64.b64decode(data["key"], validate=True)
        if hashlib.sha256(public).hexdigest() != peer.id:
            raise ValueError("LAN peer identity changed")
        key = serialization.load_der_public_key(public)
        if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
            raise ValueError("Invalid LAN peer key")
        key.verify(base64.b64decode(data["proof"], validate=True),
                   f"{server.PROTOCOL}:pair-response:{nonce}".encode(), ec.ECDSA(hashes.SHA256()))

    def pair(self, peer):
        for _ in range(50):
            self.check()
            payload = self.signed(peer, "/pair")
            status, data = self.request(peer.address, "/pair", payload)
            if status == 200:
                self.verify(peer, payload["nonce"], data)
                if not server.remember(peer.id, peer.name, peer.address):
                    raise ValueError("LAN peer cannot be remembered")
                return
            if status != 202:
                raise ValueError("Pairing rejected")
            self.cancelled.wait(1.8)
        raise TimeoutError("Pairing timed out")

    def unpair(self, peer, trust_path):
        self.check()
        payload = self.signed(peer, "/unpair", peer.id)
        status, data = self.request(peer.address, "/unpair", payload)
        if status != 200:
            raise ValueError("Unpairing rejected")
        self.verify(peer, payload["nonce"], data)
        self.check()
        server.forget("", peer.id, trust_path=trust_path)

    def offer(self, peer, progress):
        self.pair(peer)
        request_id = uuid4().hex

        def state(path):
            status, data = self.request(peer.address, path, self.signed(peer, path, request_id))
            if status != 200:
                raise ValueError("Transfer offer rejected")
            return data["status"]

        result = state("/offer")
        try:
            for _ in range(210):
                self.check()
                if result not in ("pending", "accepted"):
                    return result
                progress("archive_lan_offer_accepted" if result == "accepted" else "archive_lan_offer_wait")
                self.cancelled.wait(1.8)
                result = state("/offer-status")
            raise TimeoutError("Transfer offer timed out")
        except Cancelled:
            if result == "pending":
                state("/offer-cancel")
            raise

    def download(self, peer, destination, progress):
        self.pair(peer)
        self.check()
        payload = self.signed(peer, "/bundle")
        connection = self.connection(peer.address, 8)
        try:
            connection.request("POST", "/bundle", json.dumps(payload), {"Content-Type": "application/json"})
            # Export can take several minutes on a phone. Keep the dialog responsive.
            self.download_socket = connection.sock
            self.check()
            self.download_socket.settimeout(240)
            response = connection.getresponse()
            size = int(response.getheader("Content-Length", "0"))
            if response.status != 200 or not 1 <= size <= min(MAX_BYTES, shutil.disk_usage(destination.parent).free):
                raise ValueError("Transfer unavailable or archive size invalid")
            received = 0
            previous = -1
            with destination.open("wb") as target:
                while received < size:
                    self.check()
                    block = response.read(min(256 * 1024, size - received))
                    if not block:
                        raise OSError("Incomplete agent archive")
                    target.write(block)
                    received += len(block)
                    percent = received * 100 // size
                    if percent != previous:
                        progress("archive_lan_percent", percent)
                        previous = percent
            self.check()
        finally:
            self.download_socket = None
            connection.close()
