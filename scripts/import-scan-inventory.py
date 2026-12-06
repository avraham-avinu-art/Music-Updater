#!/usr/bin/env python3
"""Merge measurements from the approved daily scan into the exact APK inputs.

Only public identities in the current live catalog or the previously committed
inventory can be updated. Preserve known historical identities and retain
valid measurements across failed/provider-deferred scans.
"""
import argparse
import collections
import gzip
import hashlib
import json
import pathlib
import runpy
import tempfile
import unittest

REC = runpy.run_path(str(pathlib.Path(__file__).with_name("recover-file-inventory.py")))
key = REC["key"]
load_gzip = REC["load_gzip"]
merge = REC["merge"]

def combine(snapshot, base, scan):
    catalog = snapshot["items"]
    # The historical package can include known observations absent from the
    # current live feed. They must never disappear merely because of a refresh.
    known = catalog + base.get("observations", []) + base.get("attempts", [])
    result = merge(known, [base, scan])
    by_key = {key(row): row for row in result["observations"]}
    for old in base.get("observations", []):
        if not REC["valid_observation"](old) or not REC["valid_time"](old):
            raise ValueError("Committed inventory contains an invalid observation")
        new = by_key.get(key(old))
        if new is None:
            raise ValueError("Previously verified identity disappeared")
        changed = any(old.get(field) and new.get(field) and
                      str(old[field]).lower() != str(new[field]).lower()
                      for field in ("size", "md5"))
        for field in ("size", "durationMs", "md5", "bitrateKbps",
                      "sampleRateHz", "channels", "codec"):
            if old.get(field) and not new.get(field) and not changed:
                raise ValueError("Lost compatible previously verified " + field)
    result["observations"].sort(key=key)
    result["attempts"].sort(key=key)
    return result

def digest(raw):
    return hashlib.sha256(raw).hexdigest()

def main():
    p = argparse.ArgumentParser()
    p.add_argument("--snapshot", type=pathlib.Path)
    p.add_argument("--inventory", type=pathlib.Path)
    p.add_argument("--scan", type=pathlib.Path)
    p.add_argument("--report", type=pathlib.Path)
    p.add_argument("--self-test", action="store_true")
    a = p.parse_args()
    if a.self_test:
        unittest.main(argv=["merge-scan-inventory"], exit=True)
    if not all((a.snapshot, a.inventory, a.scan, a.report)):
        p.error("snapshot, inventory, scan and report are required")
    snapshot = json.loads(gzip.decompress(a.snapshot.read_bytes()))
    base_raw, scan_raw = a.inventory.read_bytes(), a.scan.read_bytes()
    base, scan = load_gzip(base_raw), load_gzip(scan_raw)
    result = combine(snapshot, base, scan)
    raw = gzip.compress(json.dumps(result, ensure_ascii=False, separators=(",", ":"),
                                    sort_keys=True).encode("utf-8"), compresslevel=9, mtime=0)
    report = {"baseSha256": digest(base_raw), "scanSha256": digest(scan_raw),
              "mergedSha256": digest(raw), "baseObservations": len(base["observations"]),
              "scanObservations": len(scan["observations"]),
              "mergedObservations": len(result["observations"]),
              "observationsBySource": dict(collections.Counter(r["source"] for r in result["observations"]))}
    temp = a.inventory.with_suffix(".incoming")
    temp.write_bytes(raw)
    temp.replace(a.inventory)
    a.report.parent.mkdir(parents=True, exist_ok=True)
    a.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(json.dumps(report, sort_keys=True))

class Tests(unittest.TestCase):
    def row(self, **kw):
        return dict({"source": "bot", "id": "a", "url": "https://example.invalid/a",
                     "revision": "", "checkedAt": 10, "size": 1000, "durationMs": 8000,
                     "md5": "", "method": "verified-audio-header"}, **kw)
    def inv(self, *rows):
        return {"version": 1, "observations": list(rows), "attempts": []}
    def test_preserves_historical_fields_and_rejects_unknown_identity(self):
        old = self.row()
        historical = self.row(id="historical", url="https://example.invalid/historical")
        scan = self.inv(self.row(checkedAt=20, durationMs=0),
                        self.row(id="unknown", url="https://example.invalid/unknown"))
        result = combine({"items": [old]}, self.inv(old, historical), scan)
        self.assertEqual([x["id"] for x in result["observations"]], ["a", "historical"])
        self.assertEqual(result["observations"][0]["durationMs"], 8000)
    def test_retains_verified_new_measurement(self):
        old = self.row(durationMs=0)
        scan = self.inv(self.row(checkedAt=20, durationMs=10000))
        result = combine({"items": [old]}, self.inv(old), scan)
        self.assertEqual(result["observations"][0]["durationMs"], 10000)
    def test_changed_file_does_not_inherit_obsolete_duration(self):
        old = self.row()
        scan = self.inv(self.row(checkedAt=20, size=2000, durationMs=0))
        result = combine({"items": [old]}, self.inv(old), scan)
        self.assertEqual(result["observations"][0]["size"], 2000)
        self.assertEqual(result["observations"][0]["durationMs"], 0)

if __name__ == "__main__":
    main()
