"""Loopback-only probe of SQLite rsync over the AI-Lamp migration port."""

import argparse
from hashlib import file_digest
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import socket
from contextlib import closing
import sqlite3
import subprocess
import tempfile
import sys
import threading
import time
import zipfile
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
from agent_sync_role import RoleJournal


def sync(executable, origin, replica, port):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_POST(self):
            if self.path != "/sqlite-sync":
                self.send_error(404)
                return
            self.send_response(101)
            self.send_header("Connection", "Upgrade")
            self.send_header("Upgrade", "ailamp-sqlite-rsync")
            self.end_headers()
            self.close_connection = True
            try:
                subprocess.run(
                    [executable, "--origin", origin, "replica"],
                    stdin=self.connection, stdout=self.connection, timeout=30, check=True,
                )
            except (OSError, subprocess.SubprocessError) as error:
                failures.append(error)

    failures = []
    with HTTPServer(("127.0.0.1", port), Handler) as server:
        worker = threading.Thread(target=server.handle_request, daemon=True)
        worker.start()
        connection = HTTPConnection("127.0.0.1", server.server_port, timeout=5)
        try:
            connection.request("POST", "/sqlite-sync", headers={
                "Connection": "Upgrade", "Upgrade": "ailamp-sqlite-rsync",
            })
            network = connection.sock
            # An unbuffered reader preserves protocol bytes arriving with the headers.
            with network.makefile("rb", buffering=0) as response:
                if not response.readline(4096).startswith(b"HTTP/1.1 101 "):
                    raise RuntimeError("SQLite migration upgrade refused")
                for _ in range(32):
                    if response.readline(4096) == b"\r\n":
                        break
                else:
                    raise RuntimeError("Invalid SQLite migration response")
            network.settimeout(30)
            relay, child = socket.socketpair()
            totals = [0, 0]

            def forward(source, target, direction):
                try:
                    while block := source.recv(65536):
                        target.sendall(block)
                        totals[direction] += len(block)
                except OSError as error:
                    failures.append(error)
                finally:
                    try:
                        target.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass

            with relay, child:
                with subprocess.Popen(
                    [executable, "--replica", "origin", replica], stdin=child, stdout=child,
                ) as process:
                    child.close()
                    pumps = [
                        threading.Thread(target=forward, args=(network, relay, 0)),
                        threading.Thread(target=forward, args=(relay, network, 1)),
                    ]
                    for pump in pumps:
                        pump.start()
                    try:
                        if process.wait(timeout=30):
                            raise RuntimeError("SQLite replica process failed")
                    except subprocess.TimeoutExpired:
                        process.kill()
                        raise
                    finally:
                        for pump in pumps:
                            pump.join()
        finally:
            connection.close()
            worker.join(timeout=35)
    if failures:
        raise RuntimeError("SQLite transport failed") from failures[0]
    return totals


def check_replica(origin, replica):
    with closing(sqlite3.connect(origin)) as source, closing(sqlite3.connect(replica)) as target:
        integrity = target.execute("PRAGMA integrity_check").fetchone()[0]
        query = "SELECT * FROM messages ORDER BY id"
        if integrity != "ok" or source.execute(query).fetchall() != target.execute(query).fetchall():
            raise RuntimeError("Replica differs from source")


def handoff(executable, port, origin, replica, source_role, target_role, source, target):
    agent = "test-agent"
    owner, epoch = source_role.owner(agent)
    if owner != source or target_role.owner(agent) != (source, epoch):
        raise RuntimeError("The test devices disagree about the current owner")
    transfer = uuid4().hex
    with origin.open("rb") as database:
        snapshot = file_digest(database, "sha256").hexdigest()
    proposal = (agent, source, target, epoch, snapshot)
    source_role.prepare(transfer, *proposal)
    target_role.prepare(transfer, *proposal)
    with tempfile.TemporaryDirectory(dir=replica.parent) as directory:
        stage = Path(directory) / "replica.db"
        with closing(sqlite3.connect(replica)) as local, closing(sqlite3.connect(stage)) as staged:
            local.backup(staged)
        received, sent = sync(executable, origin, stage, port)
        check_replica(origin, stage)
        stage.replace(replica)
    # Simulate a lost commit response. The receiver recovers the durable
    # result from a newly opened source journal before it records activation.
    source_role.commit(transfer, proposal)
    receipt = RoleJournal(source_role.path).status(transfer)
    if receipt != (*proposal, "committed"):
        raise RuntimeError("The source did not persist its release")
    target_role.commit(transfer, receipt[:-1])
    if source_role.owner(agent) != (target, epoch + 1) or target_role.owner(agent) != (target, epoch + 1):
        raise RuntimeError("The test devices disagree about the new owner")
    print(f"{source} → {target}: active = {target} (epoch {epoch + 1}); "
          f"{received:,} bytes received + {sent:,} sent")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("executable", type=lambda value: str(Path(value).resolve()))
    parser.add_argument("--port", type=int, default=54321)
    parser.add_argument("--handoff", action="store_true", help="Simulate two changes of active device")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        origin, replica = root / "origin.db", root / "replica.db"
        with closing(sqlite3.connect(origin)) as source, closing(sqlite3.connect(replica)) as target:
            source.execute("CREATE TABLE messages (id INTEGER PRIMARY KEY, body BLOB)")
            source.executemany("INSERT INTO messages(body) VALUES(randomblob(2000))", [()] * 8192)
            source.commit()
            source.backup(target)
            source.executemany("INSERT INTO messages(body) VALUES(?)", [(b"new message",)] * 12)
            source.commit()
        if args.handoff:
            phone = RoleJournal(root / "phone-role.db")
            tablet = RoleJournal(root / "tablet-role.db")
            phone.bootstrap("test-agent", "phone")
            tablet.bootstrap("test-agent", "phone")
            handoff(args.executable, args.port, origin, replica, phone, tablet, "phone", "tablet")
            with closing(sqlite3.connect(replica)) as active, active:
                active.execute("INSERT INTO messages(body) VALUES(?)", (b"continued on tablet",))
            handoff(args.executable, args.port, replica, origin, tablet, phone, "tablet", "phone")
            return
        started = time.monotonic()
        received, sent = sync(args.executable, origin, replica, args.port)
        elapsed = time.monotonic() - started
        check_replica(origin, replica)
        archive = root / "origin.zip"
        started = time.monotonic()
        with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED) as output:
            output.write(origin, "origin.db")
        zip_elapsed = time.monotonic() - started
        print(f"SQLite rsync: {received:,} bytes received + {sent:,} sent in {elapsed:.3f}s")
        print(f"SQLite file: {origin.stat().st_size:,} bytes; ZIP: {archive.stat().st_size:,} bytes in {zip_elapsed:.3f}s")


if __name__ == "__main__":
    main()
