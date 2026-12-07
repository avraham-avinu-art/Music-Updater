#!/usr/bin/env python3
"""Produce a coverage report from the actual signed APK, not the scan input."""
import argparse
import collections
import hashlib
import json
import pathlib
import sqlite3
import tempfile
import zipfile


def audit(apk_path, build_report):
    counts = collections.defaultdict(collections.Counter)
    with zipfile.ZipFile(apk_path) as apk, tempfile.TemporaryDirectory() as tmp:
        raw = apk.read("assets/catalog-ready-20261203.db")
        path = pathlib.Path(tmp) / "catalog.db"
        path.write_bytes(raw)
        generation = apk.read("assets/catalog-version.txt").decode("utf-8").strip()
        with sqlite3.connect(path) as db:
            if db.execute("PRAGMA quick_check").fetchone() != ("ok",):
                raise ValueError("Invalid signed APK database")
            for source, item, url, revision, size, duration in db.execute("""
                SELECT i.source,i.item,f.url,f.revision,f.size,f.duration_ms
                FROM items i LEFT JOIN catalog_file_info f USING(source,id)
            """):
                row = json.loads(item)
                if (url, revision) == (row.get("url", ""), row.get("revision", "")):
                    if size:
                        row["size"] = size
                    if duration:
                        row["durationMs"] = duration
                c = counts[source]
                has_size, has_duration = bool(row.get("size")), bool(row.get("durationMs"))
                c["rows"] += 1
                c["size"] += has_size
                c["durationMs"] += has_duration
                c["both"] += has_size and has_duration
                c["missingSize"] += not has_size
                c["missingDuration"] += not has_duration
                c["missingEither"] += not (has_size and has_duration)
        db_sha = hashlib.sha256(raw).hexdigest()
    expected = build_report["coverage"]
    if set(counts) != set(expected):
        raise ValueError("Signed APK and build audit have different source sets")
    for source, c in counts.items():
        for field in ("rows", "size", "durationMs"):
            if c[field] != expected[source][field]:
                raise ValueError(f"Signed APK count differs from build: {source}/{field}")
    total = collections.Counter()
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


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", type=pathlib.Path, required=True)
    parser.add_argument("--build-report", type=pathlib.Path, required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    report = audit(args.apk, json.loads(args.build_report.read_text()))
    args.output.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    print(json.dumps({"bySource": report["bySource"], "total": report["total"]}, sort_keys=True))
