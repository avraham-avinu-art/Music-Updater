#!/usr/bin/env python3
"""Recover explicit fields from the already validated public catalog, without audio requests.

Keep rounded display sizes separate. Never transfer metadata between different files.
"""
import collections
import gzip
import json
import pathlib
import re
import runpy
import sys
import time
import unittest
import urllib.parse

ROOT = pathlib.Path("catalog-seed")
METHOD = "provider-catalog-metadata"
LIMITS = {"size": 64 * 1024**3, "durationMs": 86400000}
SOURCES = {"news", "nigun", "shmil", "bot"}

def explicit(row, field):
    value = row.get(field, 0)
    return value if type(value) is int and 0 < value <= LIMITS[field] else 0

def archive_hint(row):
    path = urllib.parse.unquote(urllib.parse.urlsplit(row.get("url", "")).path)
    name = row.get("fileName", "")
    mime = row.get("mime", "").split(";")[0].lower()
    return mime in {"application/zip","application/x-zip-compressed","application/vnd.rar","application/x-rar-compressed","application/x-7z-compressed","application/gzip","application/x-gzip","application/x-bzip2","application/x-xz","application/zstd","application/x-tar","application/vnd.ms-cab-compressed","application/x-arj","application/x-lzma","application/x-lz4","application/x-compress"} or any(
        isinstance(v, str) and v.lower().endswith((".zip",".rar",".7z",".tar",".gz",".tgz",".bz2",".tbz",".tbz2",".xz",".txz",".zst",".tzst",".cab",".arj",".lzma",".lz4",".z")) for v in (path, name))

def reconcile(rows, old, key, now):
    known = {key(r): r for r in old["observations"]}
    recovered = []
    counts = collections.defaultdict(collections.Counter)
    for row in rows:
        source = row.get("source")
        if source not in SOURCES or not row.get("id") or not row.get("url"):
            continue
        k = key(row)
        prior = known.get(k, {})
        c = counts[source]
        c["rows"] += 1
        archive = archive_hint(row)
        if archive:
            c["archiveRows"] += 1
        if not prior.get("size") and row.get("sizeEstimate", 0):
            c["displaySizeOnly"] += 1
        values = {f: explicit(row, f) for f in LIMITS if not archive or f == "size"}
        if any(prior.get(f) and v and prior[f] != v for f, v in values.items()):
            c["conflictingIdentityFields"] += 1
            continue
        fields = {f: v for f, v in values.items() if v and not prior.get(f)}
        if not fields:
            continue
        recovered.append(dict(zip(("source", "id", "url", "revision"), k),
                              **fields, method=METHOD, checkedAt=now,
                              fieldEvidence={f: [v, METHOD, now] for f, v in fields.items()}))
        for f in fields:
            c["recovered_" + f] += 1
    return recovered, counts

def merge_retained(merge, rows, old, observations):
    # Providers can change download routes. Retain previously measured identities
    # under their original URLs. Only current rows may supply new observations.
    identities = rows + old["observations"] + old.get("attempts", [])
    return merge(identities, [old, {"version": 1, "observations": observations, "attempts": []}])

def main():
    rec = runpy.run_path("scripts/recover-file-inventory.py")
    rows = json.loads(gzip.decompress((ROOT / "verified-live.json.gz").read_bytes()))["items"]
    target = ROOT / rec["NAME"]
    old = rec["load_gzip"](target.read_bytes())
    now = int(time.time() * 1000)
    observations, counts = reconcile(rows, old, rec["key"], now)
    if observations:
        merged = merge_retained(rec["merge"], rows, old, observations)
        after = {rec["key"](r): r for r in merged["observations"]}
        for row in old["observations"]:
            if any(row.get(f) and after.get(rec["key"](row), {}).get(f) != row[f] for f in LIMITS):
                raise ValueError("Refusing to lose an existing observation")
        for row in observations:
            if any(row.get(f) and after.get(rec["key"](row), {}).get(f) != row[f] for f in LIMITS):
                raise ValueError("Recovered explicit metadata was not retained")
        temp = target.with_suffix(".incoming")
        temp.write_bytes(gzip.compress(json.dumps(merged, ensure_ascii=False, separators=(",", ":")).encode(), compresslevel=9, mtime=0))
        temp.replace(target)
    report = {"checkedAt": now, "sources": counts, "mediaRequests": 0,
              "publishedSizesAcceptedAsComplete": True, "recoveredObservations": len(observations)}
    pathlib.Path("published-catalog-fields-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, sort_keys=True))

class Tests(unittest.TestCase):
    @staticmethod
    def key(row):
        return (row["source"], row["id"], row["url"], row.get("revision", ""))
    def row(self, **kwargs):
        return dict({"source": "nigun", "id": "n:1", "url": "https://example.invalid/a.mp3"}, **kwargs)
    def test_recovers_explicit_duration_without_audio(self):
        out, _ = reconcile([self.row(durationMs=123000, size=4500000)], {"observations": []}, self.key, 100)
        self.assertEqual(out[0]["durationMs"], 123000)
        self.assertEqual(out[0]["size"], 4500000)
        self.assertEqual(out[0]["fieldEvidence"]["durationMs"], [123000, METHOD, 100])
    def test_changed_route_keeps_old_measurement_separate(self):
        old = {"version": 1, "observations": [self.row(size=1000, checkedAt=10,
               method="verified-audio-header")], "attempts": []}
        rows = [self.row(url="https://example.invalid/dl/a.mp3", durationMs=9000)]
        additions, _ = reconcile(rows, old, self.key, 100)
        result = merge_retained(runpy.run_path("scripts/recover-file-inventory.py")["merge"],
                                rows, old, additions)
        by_url = {r["url"]: r for r in result["observations"]}
        self.assertEqual(by_url[self.row()["url"]]["size"], 1000)
        self.assertFalse(by_url[rows[0]["url"]].get("size"))
        self.assertEqual(by_url[rows[0]["url"]]["durationMs"], 9000)
    def test_display_size_not_promoted(self):
        out, counts = reconcile([self.row(sizeEstimate=4500000)], {"observations": []}, self.key, 100)
        self.assertFalse(out)
        self.assertEqual(counts["nigun"]["displaySizeOnly"], 1)
    def test_conflict_does_not_merge(self):
        out, _ = reconcile([self.row(size=2000, durationMs=1000)], {"observations": [self.row(size=1000)]}, self.key, 100)
        self.assertFalse(out)
    def test_zip_is_not_single_audio(self):
        out, counts = reconcile([self.row(url="https://example.invalid/a.zip", size=10000, durationMs=2000)], {"observations": []}, self.key, 100)
        self.assertEqual(out[0]["size"],10000)
        self.assertNotIn("durationMs",out[0])
        self.assertEqual(counts["nigun"]["archiveRows"], 1)
    def test_identity_not_transferred(self):
        out, _ = reconcile([self.row()], {"observations": [self.row(id="n:2", durationMs=1000)]}, self.key, 100)
        self.assertFalse(out)
    def test_boolean_and_strings_are_not_bytes(self):
        out, _ = reconcile([self.row(size=True, durationMs="1000")], {"observations": []}, self.key, 100)
        self.assertFalse(out)

if __name__ == "__main__":
    if "--self-test" in sys.argv:
        unittest.main(argv=[sys.argv[0]])
    else:
        main()
