#!/usr/bin/env python3
"""Verify and package a public-only SQLite snapshot for client distribution."""
import argparse
import collections
import gzip
import hashlib
import json
import pathlib
import re
import shutil
import sqlite3
import tempfile
import time
import unittest

SOURCES = {"bot", "news", "nigun", "shmil"}
MINIMUM = {"bot": 10237, "news": 5131, "nigun": 9552, "shmil": 915}
TABLES = {"items", "coverage", "seed_imports", "full_catalog", "query_coverage",
          "catalog_analysis", "catalog_file_info"}
SQLITE_STATS={"sqlite_stat1","sqlite_stat4"}
MAX_RAW = 256 * 1024 * 1024
MAX_PACKED = 64 * 1024 * 1024

def sha256(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()

def checked_snapshot(db_path, snapshot_path, minimum=MINIMUM):
    if not 0 < db_path.stat().st_size <= MAX_RAW:
        raise ValueError("Invalid uncompressed catalog length")
    with db_path.open("rb") as f:
        if f.read(16) != b"SQLite format 3\0":
            raise ValueError("Invalid SQLite header")
    snap = json.loads(snapshot_path.read_text(encoding="utf-8"))
    audit = snap.get("weeklyAudit", {})
    last = snap.get("weeklySourceCheckedAt", {})
    checked = snap.get("weeklyCheckedAt", 0)
    if checked and not any(v.get("status") == "verified" for v in audit.values()):
        raise ValueError("No fresh verified sources")
    if not set(audit).issubset(SOURCES) or not set(last).issubset(SOURCES):
        raise ValueError("Unexpected source in freshness report")
    db = sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)
    try:
        db.execute("PRAGMA trusted_schema=OFF")
        if db.execute("PRAGMA user_version").fetchone()[0] != 4:
            raise ValueError("Unsupported archive schema")
        if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
            raise ValueError("Invalid SQLite integrity")
        objects = db.execute("SELECT type,name FROM sqlite_master WHERE type!='index'").fetchall()
        names = {name for kind,name in objects if kind == "table"}
        if names - (TABLES|SQLITE_STATS) or not TABLES.issubset(names) or any(kind!="table" for kind,_ in objects):
            raise ValueError("Unexpected or missing archive table: "+repr(sorted(names)))
        counts = dict(db.execute("SELECT source,count(*) FROM items GROUP BY source"))
        if set(counts) != SOURCES or any(counts.get(s,0)<n for s,n in minimum.items()):
            raise ValueError("Missing source or regression below historical count")
        for table in TABLES:
            for (s,) in db.execute("SELECT DISTINCT source FROM "+table):
                if s not in SOURCES:
                    raise ValueError("Private or unexpected source in "+table)
        ids = set()
        for source, identity, item in db.execute("SELECT source,id,item FROM items"):
            row = json.loads(item)
            if row.get("source") != source or row.get("id") != identity:
                raise ValueError("Inconsistent row identity")
            if row.get("driveSourceId") or row.get("driveSourceName") or row.get("parentFolderId") or row.get("parentFolderName"):
                raise ValueError("Private folder metadata in public catalog")
            ids.add((source,identity))
        if any((row.get("source"),row.get("id")) not in ids for row in snap["items"]):
            raise ValueError("Previously retained public identity missing")
        for period in snap["coverage"]:
            existing=db.execute("SELECT checked_at FROM coverage WHERE source=? AND start=? AND end=?",
                (period["source"],period["from"],period["to"])).fetchone()
            if not existing or existing[0]<period.get("checkedAt",snap["checkedAt"]):
                raise ValueError("Previously retained coverage missing or stale")
        for source in snap["fullCatalog"]:
            existing=db.execute("SELECT checked_at FROM full_catalog WHERE source=?",(source,)).fetchone()
            if not existing or existing[0]<snap.get("fullCatalogCheckedAt",{}).get(source,snap["checkedAt"]):
                raise ValueError("Previously retained name coverage missing")
        details = {}
        for source in SOURCES:
            details[source]={"observations":0,"exactSize":0,"estimatedSize":0,"duration":0}
        for source,n,size,estimate,duration in db.execute("SELECT source,count(*),sum(size>0),sum(estimate>0),sum(duration_ms>0) FROM catalog_file_info GROUP BY source"):
            details[source] = {"observations": n, "exactSize": size, "estimatedSize":estimate,"duration": duration}
        versions = {v for (v,) in db.execute("SELECT version FROM seed_imports")}
        if len(versions)!=1 or not re.fullmatch(r"20261203-ready-v10-[0-9a-f]{64}",next(iter(versions))):
            raise ValueError("Invalid packaged snapshot marker")
        return {"catalogVersion":next(iter(versions)), "counts": counts, "details": details, "sourceCheckedAt":last,
                "fullCatalogCheckedAt": dict(db.execute("SELECT source,checked_at FROM full_catalog")),
                "weeklyCheckedAt":checked,
                "sourceStatus":{s: audit.get(s,{}).get("status","historical") for s in sorted(SOURCES)}}
    finally:
        db.close()

def package(db, snap, out, minimum=MINIMUM):
    report=checked_snapshot(db,snap,minimum)
    out.mkdir(parents=True,exist_ok=True)
    packed=out/"catalog.db.gz"
    begin=time.monotonic()
    with db.open("rb") as src, packed.open("wb") as target:
        with gzip.GzipFile(filename="",mode="wb",fileobj=target,compresslevel=9,mtime=0) as dst:
            shutil.copyfileobj(src,dst,65536)
    if not 0<packed.stat().st_size<=MAX_PACKED:
        raise ValueError("Invalid compressed catalog length")
    h=hashlib.sha256(); size=0
    with gzip.open(packed,"rb") as src:
        for chunk in iter(lambda:src.read(65536),b""):
            size+=len(chunk)
            if size>MAX_RAW: raise ValueError("Expansion beyond limit")
            h.update(chunk)
    if size!=db.stat().st_size or h.hexdigest()!=sha256(db):
        raise ValueError("Compression round trip mismatch")
    manifest={"formatVersion":1,"schemaVersion":4,"identityVersion":"20261203-ready-v10",
              "compression":"gzip","file":"catalog.db.gz",
              "compressedBytes":packed.stat().st_size,"compressedSha256":sha256(packed),
              "databaseBytes":size,"databaseSha256":h.hexdigest(),**report}
    (out/"manifest.json").write_text(json.dumps(manifest,sort_keys=True,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print("WEEKLY_PACKAGE",json.dumps(manifest,ensure_ascii=False),"elapsedMs=",round((time.monotonic()-begin)*1000))
    return manifest

class OfflineTests(unittest.TestCase):
    def fixture(self, folder):
        db_path=folder/"test.db"; snap=folder/"snapshot.json"
        with sqlite3.connect(db_path) as db:
            db.execute("PRAGMA user_version=4")
            db.execute("CREATE TABLE items(source,id,start,end,item,words,PRIMARY KEY(source,id))")
            db.execute("CREATE TABLE coverage(source,start,end,checked_at,PRIMARY KEY(source,start,end))")
            db.execute("CREATE TABLE full_catalog(source PRIMARY KEY,checked_at)")
            db.execute("CREATE TABLE seed_imports(source,version)")
            for table in ("query_coverage","catalog_analysis"):
                db.execute("CREATE TABLE "+table+"(source)")
            db.execute("CREATE TABLE catalog_file_info(source,size,estimate,duration_ms)")
            rows=[]
            for s in sorted(SOURCES):
                row={"source":s,"id":s+":fixture","title":"Fixture"}
                db.execute("INSERT INTO items VALUES(?,?,1,2,?,'fixture')",(s,row["id"],json.dumps(row)))
                db.execute("INSERT INTO coverage VALUES(?,1,2,10)",(s,))
                db.execute("INSERT INTO full_catalog VALUES(?,10)",(s,))
                db.execute("INSERT INTO seed_imports VALUES(?,?)",(s,"20261203-ready-v10-"+"0"*64))
                rows.append(row)
        snap.write_text(json.dumps({"checkedAt":10,"items":rows,"coverage":[{"source":s,"from":1,"to":2} for s in SOURCES],"fullCatalog":sorted(SOURCES)}),encoding="utf-8")
        return db_path,snap
    def test_offline_roundtrip(self):
        with tempfile.TemporaryDirectory() as root:
            p=pathlib.Path(root); db,snap=self.fixture(p)
            out=p/"output"; manifest=package(db,snap,out,{s:1 for s in SOURCES})
            self.assertEqual(gzip.decompress((out/"catalog.db.gz").read_bytes()),db.read_bytes())
            self.assertEqual(manifest["databaseSha256"],sha256(db))
    def test_private_rows_rejected(self):
        with tempfile.TemporaryDirectory() as root:
            p=pathlib.Path(root); db,snap=self.fixture(p)
            with sqlite3.connect(db) as c:c.execute("UPDATE items SET item=? WHERE source='bot'",(json.dumps({"source":"bot","id":"bot:fixture","parentFolderId":"private"}),))
            with self.assertRaises(ValueError):package(db,snap,p/"out",{s:1 for s in SOURCES})
    def test_lost_coverage_rejected(self):
        with tempfile.TemporaryDirectory() as root:
            p=pathlib.Path(root); db,snap=self.fixture(p)
            with sqlite3.connect(db) as c:c.execute("DELETE FROM coverage WHERE source='bot'")
            with self.assertRaises(ValueError):package(db,snap,p/"out",{s:1 for s in SOURCES})
    def test_all_sources_failed_rejected(self):
        with tempfile.TemporaryDirectory() as root:
            p=pathlib.Path(root); db,snap=self.fixture(p)
            value=json.loads(snap.read_text());value.update(weeklyCheckedAt=20,weeklyAudit={"bot":{"status":"retained"}})
            snap.write_text(json.dumps(value))
            with self.assertRaises(ValueError):package(db,snap,p/"out",{s:1 for s in SOURCES})
    def test_wrong_schema_rejected(self):
        with tempfile.TemporaryDirectory() as root:
            p=pathlib.Path(root); db,snap=self.fixture(p)
            with sqlite3.connect(db) as c:c.execute("PRAGMA user_version=99")
            with self.assertRaises(ValueError):package(db,snap,p/"out",{s:1 for s in SOURCES})

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--self-test",action="store_true")
    parser.add_argument("--db",type=pathlib.Path)
    parser.add_argument("--snapshot",type=pathlib.Path)
    parser.add_argument("--output",type=pathlib.Path)
    args=parser.parse_args()
    if args.self_test:
        unittest.main(argv=["weekly-package"],exit=True)
    elif args.db and args.snapshot and args.output:
        package(args.db,args.snapshot,args.output)
    else:parser.error("Provide --db, --snapshot, and --output")
