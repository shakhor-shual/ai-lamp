#!/usr/bin/env python3
"""Normalize archived chat files into session-ordered JSONL without importing them."""

import argparse
import hashlib
import heapq
import json
import math
import os
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from zoneinfo import ZoneInfo

LOCAL_ZONE = ZoneInfo("Europe/Warsaw")


def timestamp(raw):
    try:
        if isinstance(raw, (int, float)):
            return raw / 1000 if raw >= 1e11 else raw if raw > 0 else None
        parsed = datetime.fromisoformat(raw)
        # Keep original values in the export, interpret naive dates for comparisons.
        return parsed.replace(tzinfo=LOCAL_ZONE).timestamp() if parsed.tzinfo is None else parsed.timestamp()
    except (TypeError, ValueError, OverflowError):
        return None


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def normalize(source, output, report):
    records = []
    provenance = []
    lookup = {}
    sequences = defaultdict(list)
    metadata = defaultdict(list)
    counts = Counter()
    unmapped = Counter()
    for path in sorted(source.iterdir()):
        if not path.is_file() or path.suffix.lower() not in {".jsonl", ".ndjson", ".njson"}:
            continue
        session_hint = None
        occurrence = Counter()
        file_rows = []
        unassigned_rows = []
        with path.open(encoding="utf-8-sig") as file:
            for line_num, line in enumerate(file, 1):
                if not line.strip():
                    continue
                raw = json.loads(line)
                counts[path.name] += 1
                origin = [path.name, line_num]
                if raw.get("_type") == "metadata" and raw.get("key"):
                    session_hint = raw["key"]
                    metadata[session_hint].append({"source": origin, "data": raw})
                    continue
                session = raw.get("session_key") or raw.get("sessionID") or session_hint
                if not session:
                    unmapped[path.name] += 1
                    unassigned_rows.append(raw)
                file_rows.append((origin, raw, session))
        unassigned_key = "unassigned:" + hashlib.sha256(
            canonical(unassigned_rows).encode("utf-8")
        ).hexdigest()[:20]
        for origin, raw, session in file_rows:
            session = session or unassigned_key
            kind = raw.get("type") or "message"
            role = raw.get("role") or {"response": "assistant", "assistant": "assistant",
                                      "user": "user", "tool": "tool"}.get(kind)
            content = raw.get("content", raw.get("text"))
            date = raw.get("timestamp", raw.get("ts"))
            sort_time = timestamp(date)
            mid = raw.get("messageID")
            event = "message" if role else kind
            payload = {k: v for k, v in raw.items()
                       if k not in {"role", "content", "text", "timestamp", "ts", "type",
                                    "sessionID", "session_key"}}
            # A stable ID identifies a message revision only when the text also agrees.
            if mid and event == "message":
                identity = ("id", role, str(mid), canonical(content))
            elif mid:
                identity = ("event", event, str(mid), canonical(content), canonical(payload))
            elif sort_time is not None and role and content is not None:
                identity = ("dated", role, sort_time, canonical(content))
            else:
                identity = ("record", canonical(raw))
            base = (session, identity)
            occurrence[base] += 1
            key = (*base, 1 if mid else occurrence[base])
            if key not in lookup:
                lookup[key] = len(records)
                records.append({"session_key": session, "event": event, "role": role,
                                "content": content, "timestamp": date, "details": payload})
                provenance.append([])
            index = lookup[key]
            provenance[index].append({"source": origin, "timestamp": date, "details": payload})
            sequences[session, path.name].append(index)

    # Merge native lines with event-journal messages only on a unique same-session match.
    identified = defaultdict(set)
    undated_ids = defaultdict(list)
    for index, row in enumerate(records):
        if row["event"] != "message" or row["content"] is None:
            continue
        mid = row["details"].get("messageID")
        for date in {timestamp(item["timestamp"]) for item in provenance[index]} - {None}:
            key = row["session_key"], row["role"], round(date * 1_000_000), canonical(row["content"])
            if mid:
                identified[key].add(index)
            else:
                undated_ids[key].append(index)
    merged = {}
    for key, candidates in undated_ids.items():
        targets = identified.get(key, set())
        if len(candidates) == 1 and len(targets) == 1:
            source_id, target_id = candidates[0], next(iter(targets))
            merged[source_id] = target_id
            provenance[target_id].extend(provenance[source_id])
            provenance[source_id].clear()

    sessions = defaultdict(set)
    edges = defaultdict(set)
    degree = Counter()
    for (session, _), sequence in sequences.items():
        sequence = [merged.get(index, index) for index in sequence]
        sessions[session].update(sequence)
        for left, right in zip(sequence, sequence[1:]):
            if left != right and right not in edges[left]:
                edges[left].add(right)
                degree[right] += 1
    dates = [min((t for item in origins if (t := timestamp(item["timestamp"])) is not None),
                 default=math.inf) for origins in provenance]
    chronological = sorted(set(sessions) | set(metadata),
                           key=lambda s: (min((dates[i] for i in sessions[s]), default=math.inf), s))
    stats = []
    with output.open("x", encoding="utf-8") as out:
        for session in chronological:
            pending = set(sessions[session])
            ready = [(dates[i], i) for i in pending if not degree[i]]
            heapq.heapify(ready)
            conflicts = 0
            inversions = 0
            last_dated = -math.inf
            seq = 0
            while pending:
                if ready:
                    _, index = heapq.heappop(ready)
                else:
                    # Contradictory source orders leave a cycle. Break it explicitly.
                    index = min(pending, key=lambda i: (degree[i], dates[i], i))
                    conflicts += 1
                pending.remove(index)
                seq += 1
                if dates[index] != math.inf:
                    inversions += dates[index] < last_dated
                    last_dated = dates[index]
                row = records[index]
                row["seq"] = seq
                row["sources"] = [p["source"] for p in provenance[index]]
                if any((p["timestamp"], p["details"]) != (row["timestamp"], row["details"])
                       for p in provenance[index]):
                    row["source_variants"] = provenance[index]
                out.write(canonical(row) + "\n")
                for nxt in edges[index]:
                    degree[nxt] -= 1
                    if nxt in pending and degree[nxt] == 0:
                        heapq.heappush(ready, (dates[nxt], nxt))
            first = min((dates[i] for i in sessions[session]), default=math.inf)
            stats.append({"session_key": session, "records": seq,
                          "first_sort_time_utc": datetime.fromtimestamp(first, timezone.utc).isoformat()
                          if first != math.inf else None,
                          "order_conflicts": conflicts, "date_inversions": inversions,
                          "session_metadata": metadata[session]})
    with report.open("x", encoding="utf-8") as out:
        json.dump({"source_rows": dict(counts), "output_records": len(records) - len(merged),
                   "cross_format_merges": len(merged), "naive_timestamp_zone": LOCAL_ZONE.key,
                   "merged_occurrences": sum(len(p) - 1 for p in provenance if p),
                   "unassigned": dict(unmapped), "sessions": stats}, out, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    if args.output == args.report or args.output.exists() or args.report.exists():
        parser.error("Provide two distinct new output files.")
    os.umask(0o077)
    normalize(args.source, args.output, args.report)
