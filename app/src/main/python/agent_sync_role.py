"""Local journal for explicit, paired-device ownership handoffs.

A receiver may activate only after applying the staged database and verifying
an authenticated receipt from the source. Transport and runtime admission are
owned by the caller.
"""

import sqlite3
from contextlib import closing, contextmanager


class RoleConflict(RuntimeError):
    """The operation does not match the recorded owner or pending handoff."""


class RoleJournal:
    def __init__(self, path):
        self.path = path
        with self._transaction() as db:
            db.execute("""
                CREATE TABLE IF NOT EXISTS owner (
                    agent TEXT PRIMARY KEY, device TEXT NOT NULL, epoch INTEGER NOT NULL
                )
            """)
            db.execute("""
                CREATE TABLE IF NOT EXISTS handoff (
                    id TEXT PRIMARY KEY, agent TEXT NOT NULL, source TEXT NOT NULL,
                    target TEXT NOT NULL, epoch INTEGER NOT NULL, snapshot TEXT NOT NULL,
                    phase TEXT NOT NULL CHECK(phase IN ('prepared', 'committed', 'aborted'))
                )
            """)
            db.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS one_prepared_handoff
                ON handoff(agent) WHERE phase = 'prepared'
            """)

            db.execute("""
                CREATE TABLE IF NOT EXISTS runtime_role (
                    agent TEXT PRIMARY KEY, epoch INTEGER NOT NULL,
                    mode TEXT NOT NULL CHECK(mode IN ('local', 'passive'))
                )
            """)

            db.execute("""
                CREATE TABLE IF NOT EXISTS divergent_history (agent TEXT PRIMARY KEY)
            """)

    def has_divergent_history(self, agent):
        with self._transaction() as db:
            return db.execute("SELECT 1 FROM divergent_history WHERE agent = ?", (agent,)).fetchone() is not None

    def preserve_divergent_history(self, agent):
        with self._transaction() as db:
            db.execute("INSERT OR IGNORE INTO divergent_history VALUES (?)", (agent,))

    def runtime_role(self, agent, device, transition=None):
        with self._transaction() as db:
            owner = self._owner(db, agent)
            epoch = owner[1] if owner else 0
            row = db.execute(
                "SELECT mode FROM runtime_role WHERE agent = ? AND epoch = ?", (agent, epoch),
            ).fetchone()
            mode = row[0] if row else ("master" if owner is None or owner[0] == device else "passive")
            if transition == "network" and row and owner and owner[0] == device:
                db.execute("DELETE FROM runtime_role WHERE agent = ?", (agent,))
                return "master", True
            if transition == "local" and mode == "passive":
                mode = "local"
            elif transition == "conflict" and mode == "master":
                mode = "passive"
            else:
                return mode, False
            db.execute("INSERT OR REPLACE INTO runtime_role VALUES (?, ?, ?)", (agent, epoch, mode))
            return mode, True

    @contextmanager
    def _transaction(self):
        with closing(sqlite3.connect(self.path, isolation_level=None)) as db:
            db.execute("PRAGMA synchronous=FULL")
            db.execute("BEGIN IMMEDIATE")
            with db:
                yield db

    @staticmethod
    def _owner(db, agent):
        return db.execute("SELECT device, epoch FROM owner WHERE agent = ?", (agent,)).fetchone()

    @staticmethod
    def _record(db, transfer):
        return db.execute(
            "SELECT agent, source, target, epoch, snapshot, phase FROM handoff WHERE id = ?",
            (transfer,),
        ).fetchone()

    def owner(self, agent):
        with self._transaction() as db:
            return self._owner(db, agent)

    def bootstrap(self, agent, device, epoch=1):
        """Record a verified initial owner. Repeating it preserves the recorded owner."""
        if type(epoch) is not int or not 1 <= epoch < 2**63 - 1:
            raise ValueError("Invalid ownership epoch")
        with self._transaction() as db:
            db.execute("INSERT OR IGNORE INTO owner VALUES (?, ?, ?)", (agent, device, epoch))
            return self._owner(db, agent)

    def prepare(self, transfer, agent, source, target, epoch, snapshot):
        """Record the same proposed handoff on source and receiver."""
        if source == target or epoch < 1:
            raise ValueError("Invalid handoff")
        proposal = (agent, source, target, epoch, snapshot)
        with self._transaction() as db:
            record = self._record(db, transfer)
            if record is not None:
                if record[:-1] != proposal or record[-1] == "aborted":
                    raise RoleConflict("Handoff identifier has already been used")
                return
            owner = self._owner(db, agent)
            if owner != (source, epoch):
                raise RoleConflict("Device or ownership epoch has changed")
            pending = db.execute(
                "SELECT 1 FROM handoff WHERE agent = ? AND phase = 'prepared'", (agent,),
            ).fetchone()
            if pending:
                raise RoleConflict("Another handoff is already pending")
            db.execute("INSERT INTO handoff VALUES (?, ?, ?, ?, ?, ?, 'prepared')", (transfer, *proposal))

    def pending_transfer(self, agent, source, target):
        with self._transaction() as db:
            row = db.execute(
                "SELECT id FROM handoff WHERE agent = ? AND source = ? AND target = ? AND phase = 'prepared'",
                (agent, source, target),
            ).fetchone()
            return row[0] if row else None

    def status(self, transfer):
        with self._transaction() as db:
            return self._record(db, transfer)

    def commit(self, transfer, expected):
        """Fix ownership locally, with the exact proposal as the receipt payload."""
        with self._transaction() as db:
            record = self._record(db, transfer)
            if record is None or record[:-1] != expected or record[-1] == "aborted":
                raise RoleConflict("Handoff receipt does not match the pending transfer")
            agent, source, target, epoch, _ = expected
            if record[-1] == "committed":
                return record
            if self._owner(db, agent) != (source, epoch):
                raise RoleConflict("Ownership changed during handoff")
            db.execute("UPDATE owner SET device = ?, epoch = ? WHERE agent = ?", (target, epoch + 1, agent))
            db.execute("UPDATE handoff SET phase = 'committed' WHERE id = ?", (transfer,))
            return (*expected, "committed")

    def abort(self, transfer):
        with self._transaction() as db:
            cursor = db.execute(
                "UPDATE handoff SET phase = 'aborted' WHERE id = ? AND phase = 'prepared'", (transfer,),
            )
            return cursor.rowcount == 1
