"""Desktop controls for the same pairing, offers and bundle transfer as Android."""

import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from queue import Empty, SimpleQueue
from tempfile import NamedTemporaryFile
from threading import Event

from PySide6.QtCore import QTimer, Qt
from PySide6.QtWidgets import QComboBox, QDialog, QLabel, QMessageBox, QPushButton, QVBoxLayout

from . import bundle
from .lan import Cancelled, Client, Identity, Peer, current_network, server
from .paths import _write_config, read_config


class TransferDialog(QDialog):
    def __init__(self, window):
        super().__init__(window)
        self.window = window
        self.text = window.text
        self.settings = window.config.with_name("alamp_config.json")
        self.network_settings = window.config.with_name("lan-networks.json")
        self.trust_path = window.config.with_name("lan-peers.json")
        self.setMinimumWidth(420)
        self.identity = None
        self.binding = None
        self.network = None
        self.peers = {}
        self.peer_rows = None
        self.pool = ThreadPoolExecutor(max_workers=2)
        self.network_job = None
        self.job = None
        self.client = None
        self.progress = SimpleQueue()
        self.status_key = None
        self.status_values = ()
        self.handling_request = False
        self.available = False
        self.closed = False
        self.offer_id = None
        self.archive = None
        self.completion = None

        layout = QVBoxLayout(self)
        self.state = QLabel()
        self.result = QLabel()
        self.result.setWordWrap(True)
        self.result.setTextFormat(Qt.TextFormat.PlainText)
        self.selected = QComboBox()
        layout.addWidget(self.state)
        self.actions = {}

        def add(key, operation):
            button = QPushButton()
            button.clicked.connect(operation)
            self.actions[key] = button
            layout.addWidget(button)

        add("network", self.toggle_network)
        add("archive_lan_scan", self.scan)
        layout.addWidget(self.selected)
        add("archive_lan_add_peer", self.pair)
        add("archive_lan_pull", self.pull)
        add("archive_lan_push", self.push)
        add("archive_lan_unpair_working", self.unpair)
        add("cancel", self.cancel)
        layout.addWidget(self.result)
        self.selected.currentIndexChanged.connect(self.update_controls)
        self.refresh_text()
        self.update_controls()

        self.timer = QTimer(self, interval=300)
        self.timer.timeout.connect(self.tick)
        self.timer.start()
        self.age = 0

    def label(self, key, *values):
        value = self.text(key)
        for i, replacement in enumerate(values, 1):
            value = value.replace(f"%{i}$s", str(replacement)).replace(f"%{i}$d", str(replacement))
        return value.replace("%%", "%")

    def refresh_text(self):
        self.setWindowTitle(self.text("lan_title"))
        for key, button in self.actions.items():
            if key != "network":
                button.setText(self.text("unpair" if key == "archive_lan_unpair_working" else key))
        self.peer_rows = None
        if self.status_key:
            self.result.setText(self.label(self.status_key, *self.status_values))

    def message(self, key, *values):
        self.status_key, self.status_values = key, values
        self.result.setText(self.label(key, *values))

    def ask(self, key, *values):
        box = QMessageBox(self)
        box.setWindowTitle(self.text("lan_title"))
        box.setTextFormat(Qt.TextFormat.PlainText)
        box.setText(self.label(key, *values))
        box.setStandardButtons(QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No)
        box.setDefaultButton(QMessageBox.StandardButton.No)
        return box.exec() == QMessageBox.StandardButton.Yes

    def approved(self):
        return read_config(self.network_settings).get("profiles", []) if self.network_settings.exists() else []

    def toggle_network(self):
        network = self.network
        if network is None or network.wired:
            return
        try:
            approved = set(self.approved())
            allowed = network.profile in approved
            key = "archive_lan_revoke_network_question" if allowed else "archive_lan_allow_network_question"
            if self.ask(key) and self.network == network:
                if allowed:
                    approved.remove(network.profile)
                else:
                    approved.add(network.profile)
                _write_config(self.network_settings, {"profiles": sorted(approved)})
                self.refresh_network()
        except (OSError, ValueError):
            self.message("archive_portable_settings_failed")

    def refresh_network(self):
        try:
            allowed = self.network is not None and (self.network.wired or self.network.profile in self.approved())
            port = read_config(self.settings)["lan_transfer_port"] if allowed else None
            wanted = (self.network, port) if allowed else None
            if wanted != self.binding:
                self.cancel()
                server.stop()
                self.binding = None
                if wanted is not None:
                    if self.identity is None:
                        self.identity = Identity(self.window.config.with_name("lan-identity.pem"))
                    server.start(
                        str(self.window.data), str(self.window.data), self.network.address,
                        self.network.interface.network.prefixlen, port, self.identity.name,
                        self.identity.id, self.identity,
                        bundle_exporter=lambda destination: bundle.export_agent(destination, None, self.window.config),
                        trust_path=self.trust_path,
                    )
                    self.binding = wanted
            self.available = self.binding is not None
            key = "lan_disconnected" if self.network is None else (
                "archive_lan_network_allowed" if allowed else "archive_lan_network_denied"
            )
            address = f"{self.network.device} · {self.network.address}" if self.network else ""
            self.state.setText(self.label(key, address))
            self.actions["network"].setText(self.text(
                "archive_lan_revoke_network" if allowed else "archive_lan_allow_network"
            ))
        except (OSError, ValueError, KeyError, TypeError):
            self.available = False
            self.state.setText(self.text("archive_lan_state_failed"))
        self.update_controls()

    def update_controls(self):
        busy = self.job is not None
        wireless = self.network is not None and not self.network.wired
        self.actions["network"].setVisible(wireless)
        self.actions["network"].setEnabled(wireless and not busy)
        self.actions["archive_lan_scan"].setEnabled(self.available and not busy)
        self.selected.setEnabled(not busy)
        peer = self.selected.currentData()
        for key in ("archive_lan_add_peer", "archive_lan_pull", "archive_lan_push", "archive_lan_unpair_working"):
            self.actions[key].setEnabled(self.available and not busy and peer is not None)
        self.actions["cancel"].setEnabled(busy)

    def update_peers(self, trusted):
        selected = self.selected.currentData()
        rows = {}
        for record in trusted:
            address = record.get("address")
            if address:
                rows[record["id"]] = Peer(address, record.get("name") or address, record["id"])
        rows.update(self.peers)
        trusted_ids = {row["id"] for row in trusted}
        if self.peer_rows == (rows, trusted_ids):
            return
        self.peer_rows = (rows, trusted_ids)
        self.selected.blockSignals(True)
        self.selected.clear()
        for peer in sorted(rows.values(), key=lambda row: row.name.casefold()):
            key = "archive_lan_paired" if peer.id in trusted_ids else "archive_lan_unpaired"
            self.selected.addItem(f"{peer.name} ({peer.address}) · {self.text(key)}", peer)
        if selected is not None:
            for index in range(self.selected.count()):
                if self.selected.itemData(index).id == selected.id:
                    self.selected.setCurrentIndex(index)
                    break
        self.selected.blockSignals(False)
        self.update_controls()

    def post(self, key, *values):
        self.progress.put((key, values))

    def start_job(self, operation, status, completion):
        if not self.available or self.job is not None or self.window.importing:
            return False
        self.client = Client(*self.binding, self.identity, Event())
        self.completion = completion
        self.message(status)
        self.job = self.pool.submit(operation, self.client)
        self.update_controls()
        return True

    def cancel(self):
        if self.client:
            self.client.cancel()

    def scan(self):
        def found(peers):
            self.peers = {peer.id: peer for peer in peers}
            self.message("archive_lan_choose_device" if peers else "archive_lan_no_sources")
        self.start_job(lambda client: client.discover(), "lan_search", found)

    def pair(self):
        peer = self.selected.currentData()
        if peer and self.ask("archive_lan_pair_with", peer.name):
            self.start_job(lambda client: client.pair(peer), "archive_lan_pair_wait_device",
                           lambda _: self.message("archive_lan_paired_done"))

    def push(self):
        peer = self.selected.currentData()
        if peer:
            self.start_job(lambda client: client.offer(peer, self.post), "archive_lan_pair_wait_device",
                           lambda result: self.message({
                               "done": "archive_lan_offer_done", "rejected": "archive_lan_canceled",
                           }.get(result, "archive_lan_failed")))

    def unpair(self):
        peer = self.selected.currentData()
        if peer and self.ask("archive_lan_unpair_confirm", peer.name):
            self.start_job(lambda client: client.unpair(peer, self.trust_path), "archive_lan_unpair_working",
                           lambda _: self.message("archive_lan_unpaired"))

    def pull(self, peer=None, offer_id=None):
        peer = peer if isinstance(peer, Peer) else self.selected.currentData()
        if not peer or self.job is not None or not self.available:
            return
        if not self.ask("archive_lan_confirm_source", peer.name, self.text("archive_import_confirm")):
            if offer_id:
                server.offer_state(offer_id, "rejected")
            return
        try:
            with NamedTemporaryFile(prefix=".lan-agent-", suffix=".zip", dir=self.window.data, delete=False) as file:
                self.archive = Path(file.name)
        except OSError:
            self.message("archive_lan_failed")
            return
        if offer_id and not server.offer_state(offer_id, "accepted"):
            self.cleanup_archive()
            return
        self.offer_id = offer_id
        archive = self.archive

        def download(client):
            client.download(peer, archive, self.post)

        def install(_):
            self.message("archive_lan_stage_import")
            if self.window.install_archive(archive, None, confirmed=True):
                if offer_id:
                    server.offer_state(offer_id, "done")
                self.message("archive_imported")
            else:
                self.message("archive_lan_failed")

        if not self.start_job(download, "archive_lan_preparing_source", install):
            self.cleanup_archive()

    def cleanup_archive(self):
        if self.offer_id:
            server.offer_state(self.offer_id, "failed")
            self.offer_id = None
        if self.archive:
            self.archive.unlink(missing_ok=True)
            self.archive = None

    def complete_job(self):
        client, job, completion = self.client, self.job, self.completion
        self.job = self.client = self.completion = None
        try:
            result = job.result()
            client.check()
            self.handling_request = True
            completion(result)
        except Cancelled:
            self.message("archive_lan_canceled")
        except Exception:
            self.message("archive_lan_canceled" if client.cancelled.is_set() else "archive_lan_failed")
        finally:
            self.handling_request = False
            self.cleanup_archive()

    def incoming(self, state):
        if self.handling_request or self.window.importing or not self.available:
            return
        self.handling_request = True
        try:
            if state.get("pending"):
                entry = state["pending"][0]
                self.show()
                box = QMessageBox(self)
                box.setWindowTitle(self.text("lan_title"))
                box.setTextFormat(Qt.TextFormat.PlainText)
                box.setText(self.label("archive_lan_pair_request", entry["name"], entry["address"]))
                allow = box.addButton(self.text("archive_lan_allow"), QMessageBox.ButtonRole.AcceptRole)
                block = box.addButton(self.text("archive_lan_pair_block"), QMessageBox.ButtonRole.DestructiveRole)
                box.addButton(QMessageBox.StandardButton.Cancel)
                box.exec()
                decision = box.clickedButton()
                server.decide(entry["id"], decision is allow, decision is block)
            elif self.job is None and state.get("offers"):
                entry = state["offers"][0]
                self.show()
                peer = Peer(entry["address"], entry["name"], entry["peer"])
                self.pull(peer, entry["id"])
        finally:
            self.handling_request = False

    def tick(self):
        if self.closed:
            return
        if self.network_job is not None and self.network_job.done():
            network = self.network_job.result()
            self.network_job = None
            if self.network != network:
                self.peers.clear()
                self.network = network
            self.refresh_network()
        if self.network_job is None and self.age % 7 == 0:
            self.network_job = self.pool.submit(current_network)
        self.age += 1
        while True:
            try:
                key, values = self.progress.get_nowait()
                self.message(key, *values)
            except Empty:
                break
        if self.job is not None and self.job.done():
            self.complete_job()
        state = json.loads(server.status())
        self.update_peers(state.get("trusted", []))
        if self.identity and self.identity.sending.is_set() and self.job is None:
            self.state.setText(self.text("archive_lan_sending"))
        self.incoming(state)

    def shutdown(self):
        self.closed = True
        self.timer.stop()
        self.cancel()
        server.stop()
        if self.job is not None and self.archive:
            archive = self.archive
            self.job.add_done_callback(lambda _: archive.unlink(missing_ok=True))
        self.pool.shutdown(wait=False, cancel_futures=True)
