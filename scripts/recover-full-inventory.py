#!/usr/bin/env python3
"""Recover all retained measurement shards without requesting any media."""
import collections
import gzip
import json
from pathlib import Path
import runpy

seed = Path("catalog-seed")
recover = runpy.run_path("scripts/recover-file-inventory.py")
key = recover["key"]
load = recover["load_gzip"]
catalog = json.loads(gzip.decompress((seed / "verified-live.json.gz").read_bytes()))["items"]
allowed = {key(r): r for r in catalog if r.get("source") in recover["SOURCES"] and r.get("id") and r.get("url")}
target = seed / "file-details-20261203.json.gz"
prior = load(target.read_bytes())
parts = []
for i in range(64):
    path = Path("parts") / ("part-%d.gz" % i)
    if path.is_file():
        parts.append(load(path.read_bytes()))
if not parts:
    raise SystemExit("No verified measurement shards found")
merged = recover["merge"](list(allowed.values()), [prior, *parts])
old = {key(r): r for r in prior["observations"] if key(r) in allowed}
new = {key(r): r for r in merged["observations"]}
attempts = {key(r): r for r in merged["attempts"]}
scanned = {key(r) for part in parts for r in part["attempts"] if key(r) in allowed}
stats = collections.defaultdict(collections.Counter)
statuses = collections.defaultdict(collections.Counter)
for k, row in sorted(allowed.items()):
    source = row["source"]
    previous, current = old.get(k, {}), new.get(k, {})
    count = stats[source]
    count["catalog_identities"] += 1
    count["scanned_in_recovered_run"] += int(k in scanned)
    count["attempted"] += int(k in attempts)
    count["before_size"] += int(bool(previous.get("size")))
    count["before_duration"] += int(bool(previous.get("durationMs")))
    count["size"] += int(bool(current.get("size")))
    count["duration"] += int(bool(current.get("durationMs")))
    count["both"] += int(bool(current.get("size") and current.get("durationMs")))
    count["missing_size"] += int(not current.get("size"))
    count["missing_duration"] += int(not current.get("durationMs"))
    if not (current.get("size") and current.get("durationMs")):
        statuses[source][attempts.get(k, {}).get("status", "not-attempted")] += 1
report = {"shards": len(parts), "expected_shards": 64, "identities": len(allowed),
          "scanned_in_recovered_run": len(scanned), "by_source": stats,
          "remaining_by_status": statuses}
if not new.keys() >= old.keys():
    raise SystemExit("Previously verified observations were lost")
data = gzip.compress(json.dumps(merged, ensure_ascii=False, separators=(",", ":")).encode(), compresslevel=9, mtime=0)
temp = target.with_suffix(".incoming")
temp.write_bytes(data)
temp.replace(target)
Path("inventory-recovery-report.json").write_text(json.dumps(report, indent=2, sort_keys=True), encoding="utf-8")
print(json.dumps(report, indent=2, sort_keys=True))
