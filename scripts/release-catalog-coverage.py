#!/usr/bin/env python3
"""Produce a coverage report from the actual signed APK, not the scan input."""
import argparse
import collections
import hashlib
import json
import pathlib
import sqlite3
import tempfile
import unittest
import zipfile
from contextlib import closing


def audit(apk_path, build_report):
    counts = collections.defaultdict(collections.Counter)
    with zipfile.ZipFile(apk_path) as apk, tempfile.TemporaryDirectory() as tmp:
        raw = apk.read("assets/catalog-ready-20261203.db")
        path = pathlib.Path(tmp) / "catalog.db"
        path.write_bytes(raw)
        generation = apk.read("assets/catalog-version.txt").decode("utf-8").strip()
        with closing(sqlite3.connect(path)) as db:
            if db.execute("PRAGMA quick_check").fetchone() != ("ok",):
                raise ValueError("Invalid signed APK database")
            for source, item, url, revision, size, published, duration in db.execute("""
                SELECT i.source,i.item,f.url,f.revision,f.size,f.estimate,f.duration_ms
                FROM items i LEFT JOIN catalog_file_info f USING(source,id)
            """):
                row = json.loads(item)
                if (url, revision) == (row.get("url", ""), row.get("revision", "")):
                    if size:
                        row["size"] = size
                    if duration:
                        row["durationMs"] = duration
                    if published:
                        row["sizeEstimate"] = published
                c = counts[source]
                has_size, has_duration = bool(row.get("size") or row.get("sizeEstimate")), bool(row.get("durationMs"))
                c["exactSize"] += bool(row.get("size"))
                c["publishedSizeOnly"] += not row.get("size") and bool(row.get("sizeEstimate"))
                c["rows"] += 1
                c["size"] += has_size
                c["durationMs"] += has_duration
                c["both"] += has_size and has_duration
                c["missingSize"] += not has_size
                c["missingDuration"] += not has_duration
                c["missingEither"] += not (has_size and has_duration)
            if sum(c["rows"] for c in counts.values()) != db.execute("SELECT count(*) FROM items").fetchone()[0]:
                raise ValueError("Duplicate file-info rows in signed APK")
        db_sha = hashlib.sha256(raw).hexdigest()
    expected = build_report["coverage"]
    if set(counts) != set(expected):
        raise ValueError("Signed APK and build audit have different source sets")
    for source, c in counts.items():
        for field in ("rows", "size", "durationMs"):
            if c[field] != expected[source][field]:
                raise ValueError(f"Signed APK count differs from build: {source}/{field}")
    total = collections.Counter({key: 0 for key in ("rows", "size", "durationMs", "both", "missingSize", "missingDuration", "missingEither")})
    for c in counts.values():
        total.update(c)
    return {
        "basis": "signed-apk-raw-catalog-before-user-filters",
        "apkSha256": hashlib.sha256(apk_path.read_bytes()).hexdigest(),
        "databaseSha256": db_sha,
        "catalogVersion": generation,
        "bySource": dict(counts),
        "total": dict(total),
        "buildAudit": build_report,
    }


class Tests(unittest.TestCase):
    def test_identity_revision_missing_and_mismatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            dbpath = root / "catalog.db"
            with closing(sqlite3.connect(dbpath)) as db:
                db.executescript("""
                    CREATE TABLE items(source TEXT,id TEXT,item TEXT);
                    CREATE TABLE catalog_file_info(source TEXT,id TEXT,url TEXT,revision TEXT,size INTEGER,estimate INTEGER,duration_ms INTEGER);
                """)
                rows = [("nigun", "a", {"url": "u1", "revision": "v1"}),
                        ("nigun", "b", {"url": "u2", "revision": "v2", "size": 30}),
                        ("bot", "c", {"url": "u3", "durationMs": 1000, "sizeEstimate": 123})]
                db.executemany("INSERT INTO items VALUES(?,?,?)", [(s,i,json.dumps(r)) for s,i,r in rows])
                db.executemany("INSERT INTO catalog_file_info VALUES(?,?,?,?,?,?,?)", [
                    ("nigun", "a", "u1", "v1", 42, 0, 5000),
                    ("nigun", "b", "u2", "old", 999, 0, 999),
                ])
                db.commit()
            apk = root / "fixture.apk"
            with zipfile.ZipFile(apk, "w") as z:
                z.write(dbpath, "assets/catalog-ready-20261203.db")
                z.writestr("assets/catalog-version.txt", "fixture")
            expected = {"coverage": {"nigun": {"rows": 2, "size": 2, "durationMs": 1}, "bot": {"rows": 1, "size": 1, "durationMs": 1}}}
            r = audit(apk, expected)
            self.assertEqual(r["bySource"]["nigun"]["missingDuration"], 1)
            self.assertEqual(r["total"]["both"], 2)
            self.assertEqual(r["bySource"]["bot"]["publishedSizeOnly"],1)
            self.assertEqual(r["total"]["missingEither"], 1)
            self.assertEqual(r["apkSha256"], hashlib.sha256(apk.read_bytes()).hexdigest())
            expected["coverage"]["nigun"]["durationMs"] = 2
            with self.assertRaisesRegex(ValueError, "differs from build"):
                audit(apk, expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--apk", type=pathlib.Path)
    parser.add_argument("--build-report", type=pathlib.Path)
    parser.add_argument("--output", type=pathlib.Path)
    args = parser.parse_args()
    if args.self_test:
        unittest.main(argv=["release-catalog-coverage"])
    else:
        if not all((args.apk, args.build_report, args.output)):
            parser.error("--apk, --build-report and --output are required")
        report = audit(args.apk, json.loads(args.build_report.read_text()))
        args.output.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
        print(json.dumps({"bySource": report["bySource"], "total": report["total"]}, sort_keys=True))
