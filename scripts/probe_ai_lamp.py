#!/usr/bin/env python3
"""Check AI-Lamp discovery at explicit LAN or VPN addresses."""

import argparse
import http.client
import json
import time
from urllib.parse import urlsplit


def probe(address: str, timeout: float) -> None:
    target = urlsplit(address if "://" in address else f"http://{address}")
    if (target.scheme != "http" or not target.hostname or target.username is not None
            or target.path not in ("", "/") or target.query or target.fragment):
        raise ValueError("use a host or host:port")
    connection = http.client.HTTPConnection(target.hostname, target.port or 8768, timeout=timeout)
    started = time.monotonic()
    try:
        connection.connect()
        print(f"TCP {connection.sock.getpeername()[0]}:{connection.port} reachable")
        connection.request("GET", "/_ailamp/api/v1/discovery", headers={"Cache-Control": "no-cache"})
        response = connection.getresponse()
        print(f"HTTP {response.status} ({(time.monotonic() - started) * 1000:.0f} ms)")
        if response.status != 200:
            raise ValueError("discovery did not return HTTP 200")
        body = response.read(1024 * 1024 + 1)
        if len(body) > 1024 * 1024:
            raise ValueError("discovery response exceeds 1 MiB")
        roster = json.loads(body)
        print(f"Device: {roster['device_name']} ({roster['device_id']})")
        for agent in roster["agents"]:
            state = "running" if agent["running"] else "selected" if agent["active"] else "saved"
            print(f"  {state}: {agent.get('name') or agent['id']}")
    finally:
        connection.close()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("addresses", nargs="+", help="AI-Lamp host or host:port")
    parser.add_argument("--timeout", type=float, default=3, help="TCP and HTTP timeout in seconds")
    args = parser.parse_args()
    if args.timeout <= 0:
        parser.error("--timeout must be positive")
    failed = False
    for address in args.addresses:
        print(address)
        try:
            probe(address, args.timeout)
        except (OSError, ValueError, KeyError, TypeError, http.client.HTTPException) as error:
            print(f"  {type(error).__name__}: {error}")
            failed = True
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
