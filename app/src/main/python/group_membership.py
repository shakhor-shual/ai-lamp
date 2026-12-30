"""Device membership persisted independently of addresses and assistant state."""

import base64
import binascii
import hashlib
import json
import re
from uuid import UUID

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

DEVICE_ID = re.compile(r"[a-f0-9]{64}")
MAX_EVENTS = 256


def public_key(identity, encoded_key):
    if not isinstance(encoded_key, str) or len(encoded_key) > 256:
        raise ValueError("Invalid group public key")
    encoded = base64.b64decode(encoded_key, validate=True)
    if hashlib.sha256(encoded).hexdigest() != identity:
        raise ValueError("Invalid group device identity")
    key = serialization.load_der_public_key(encoded)
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("Invalid group key type")
    return key


def proof_nonce(event):
    fields = {key: value for key, value in event.items() if key != "proof"}
    payload = json.dumps(fields, sort_keys=True, separators=(",", ":"), ensure_ascii=True)
    return hashlib.sha256(("ailamp-membership-v1:" + payload).encode()).hexdigest()[:48]


def exclusion_nonce(nonce, device):
    return hashlib.sha256(f"ailamp-group-excluded-v1:{nonce}:{device}".encode()).hexdigest()[:48]


class GroupMembership:
    def __init__(self, path, identity, bridge):
        self.path = path
        self.identity = identity
        self.bridge = bridge

    def read(self):
        try:
            state = json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            state = {}
        if state.get("format") != "ailamp-group-v1":
            state = {"format": "ailamp-group-v1", "legacy": state, "events": {}}
        return state

    def write(self, state):
        from nanobot.utils.file_io import write_text_atomic

        write_text_atomic(self.path, json.dumps(state, ensure_ascii=False) + "\n")

    def members(self, state=None):
        state = self.read() if state is None else state
        if state.get("left") or state["events"].get(self.identity, {}).get("removed"):
            return {}
        members = dict(state["legacy"])
        for identity, event in state["events"].items():
            if event["removed"]:
                members.pop(identity, None)
            else:
                members[identity] = {key: event[key] for key in ("key", "name")}
        members.pop(self.identity, None)
        return members

    def leave(self):
        state = self.read()
        state["left"] = True
        self.write(state)

    def excluded(self, identity):
        return self.read()["events"].get(identity, {}).get("removed", False)

    def set(self, identity, key=None, name="", *, removed=False):
        if not isinstance(identity, str) or not DEVICE_ID.fullmatch(identity) or identity == self.identity:
            raise ValueError("Invalid membership device")
        if not removed:
            public_key(identity, key)
            if not isinstance(name, str) or not name.strip() or len(name) > 80:
                raise ValueError("Invalid group device name")
        state = self.read()
        if not removed and (state.pop("left", False) or state["events"].get(self.identity, {}).get("removed")):
            state = {"format": "ailamp-group-v1", "legacy": {}, "events": {}}
        previous = state["events"].get(identity)
        if previous is None and len(state["events"]) >= MAX_EVENTS:
            raise ValueError("Group membership limit reached")
        group = str(self.bridge.localGroupId())
        if previous is not None and previous["removed"] == removed and previous["group"] == group:
            return False
        event = {"issuer": self.identity, "device": identity, "group": str(group),
                 "version": (previous["version"] + 1 if previous else (2 if removed else 1)),
                 "removed": removed, "key": "" if removed else key, "name": "" if removed else name.strip()}
        event["proof"] = str(self.bridge.signPairResponse(proof_nonce(event)))
        state["events"][identity] = event
        state["legacy"].pop(identity, None)
        self.write(state)
        return True

    def snapshot(self):
        state = self.read()
        if state.get("left") or state["events"].get(self.identity, {}).get("removed"):
            return []
        # A previous authenticated PIN pairing supplies the bootstrap key.
        for identity, member in state["legacy"].items():
            if DEVICE_ID.fullmatch(identity):
                self.set(identity, member["key"], member["name"])
        state = self.read()
        return list(state["events"].values())

    def merge(self, events):
        if not isinstance(events, list) or len(events) > MAX_EVENTS:
            raise ValueError("Invalid group membership list")
        group = str(self.bridge.localGroupId())
        state = self.read()
        verified = []
        previous_members = self.members(state)
        keys = {identity: entry["key"] for identity, entry in previous_members.items()}
        keys[self.identity] = str(self.bridge.publicKey())
        for event in events:
            if not isinstance(event, dict) or set(event) != {
                "issuer", "device", "group", "version", "removed", "key", "name", "proof"
            }:
                raise ValueError("Invalid group event")
            issuer, device = event["issuer"], event["device"]
            if (not isinstance(issuer, str) or not DEVICE_ID.fullmatch(issuer)
                    or not isinstance(device, str) or not DEVICE_ID.fullmatch(device) or issuer == device
                    or not isinstance(event["group"], str) or str(UUID(event["group"])) != event["group"]
                    or type(event["version"]) is not int or not 1 <= event["version"] <= 2**53
                    or type(event["removed"]) is not bool or not isinstance(event["name"], str)
                    or len(event["name"]) > 80 or not isinstance(event["proof"], str) or len(event["proof"]) > 160):
                raise ValueError("Invalid group event fields")
            if event["removed"]:
                if event["key"] != "" or event["name"] != "":
                    raise ValueError("Invalid exclusion event")
            else:
                public_key(device, event["key"])
                if not event["name"].strip():
                    raise ValueError("Invalid group device name")
            if event["group"] == group:
                verified.append(event)
        # Import keys introduced by existing members before verifying their forwarded changes.
        # An excluded issuer cannot introduce new changes through another member.
        pending = verified
        blocked = {identity for identity, event in state["events"].items() if event["removed"]}
        accepted = []
        while pending:
            remaining = []
            for event in pending:
                issuer = event["issuer"]
                if issuer in blocked:
                    continue
                if issuer not in keys:
                    remaining.append(event)
                    continue
                try:
                    key = public_key(issuer, keys[issuer])
                    key.verify(base64.b64decode(event["proof"], validate=True),
                               f"ailamp-transfer-v1:pair-response:{proof_nonce(event)}".encode(),
                               ec.ECDSA(hashes.SHA256()))
                except (ValueError, binascii.Error, InvalidSignature):
                    continue
                accepted.append(event)
                if not event["removed"]:
                    keys.setdefault(event["device"], event["key"])
            if len(remaining) == len(pending):
                break
            pending = remaining
        changed = False
        for event in accepted:
            identity = event["device"]
            previous = state["events"].get(identity)
            if previous is not None:
                stamp = lambda value: (value["version"], value["removed"], value["issuer"])
                if stamp(event) <= stamp(previous):
                    continue
            elif len(state["events"]) >= MAX_EVENTS:
                continue
            state["events"][identity] = event
            state["legacy"].pop(identity, None)
            changed = True
        if changed:
            self.write(state)
        excluded = previous_members.keys() - self.members(state).keys()
        if state["events"].get(self.identity, {}).get("removed"):
            excluded = excluded | {self.identity}
        return excluded
