#!/usr/bin/env python3
"""Prepare a bounded immutable catalog package; never publish unverified rows."""
import argparse,gzip,hashlib,json,pathlib,re,shutil,sqlite3,time
p=argparse.ArgumentParser()
p.add_argument("--db",required=True,type=pathlib.Path)
p.add_argument("--version",required=True,type=pathlib.Path)
p.add_argument("--snapshot",required=True,type=pathlib.Path)
p.add_argument("--catalog-commit",required=True)
p.add_argument("--scan-commit",required=True)
p.add_argument("--build-commit",required=True)
p.add_argument("--out",required=True,type=pathlib.Path)
a=p.parse_args()
for commit in (a.catalog_commit,a.scan_commit,a.build_commit):
    if not re.fullmatch(r"[0-9a-f]{40}",commit):raise ValueError("Invalid input revision")
generation=a.version.read_text().strip()
match=re.fullmatch(r"(20261203-ready-v[0-9]+)-[0-9a-f]{64}",generation)
if not match:raise ValueError("Invalid snapshot generation")
size=a.db.stat().st_size
if not 0<size<=128*1024**2:raise ValueError("Invalid catalog size")
snapshot=json.loads(gzip.decompress(a.snapshot.read_bytes()))
expected={(r["source"],r["id"]) for r in snapshot["items"]}
if len(expected)!=len(snapshot["items"]):raise ValueError("Repeated snapshot identity")
with sqlite3.connect(a.db.resolve().as_uri()+"?mode=ro",uri=True) as db:
    if db.execute("pragma integrity_check").fetchall()!=[("ok",)]:raise ValueError("SQLite integrity failed")
    if db.execute("pragma user_version").fetchone()!=(6,):raise ValueError("Unexpected SQLite user version")
    markers=dict(db.execute("select source,version from seed_imports"))
    if markers!={s:generation for s in ("news","nigun","bot","shmil")}:raise ValueError("Catalog seed markers differ")
    rows=set(db.execute("select source,id from items"))
    if expected-rows or len(rows)>1000000:raise ValueError("Incomplete catalog identity coverage")
    if db.execute("select count(*) from items i left join catalog_duplicate_index d using(source,id) where d.id is null").fetchone()[0]:raise ValueError("Incomplete duplicate index")
    if db.execute("select count(*) from sqlite_master where type='trigger'").fetchone()[0]:raise ValueError("Unexpected SQLite trigger")
a.out.mkdir(parents=True,exist_ok=True)
packed=a.out/"catalog.sqlite.gz"
with a.db.open("rb") as source,packed.open("wb") as target:
    with gzip.GzipFile(filename="",fileobj=target,mode="wb",compresslevel=9,mtime=0) as out:
        shutil.copyfileobj(source,out,65536)
def sha(path):
    with path.open("rb") as stream:return hashlib.file_digest(stream,"sha256").hexdigest()
if not 0<packed.stat().st_size<=128*1024**2:raise ValueError("Invalid compressed size")
verified=min(snapshot.get("weeklySourceCheckedAt",{}).get(source,0) for source in ("news","nigun","shmil","bot"))
manifest={"verifiedAt":verified,"format":"music-updater-catalog-v1","schema":match[1],"generation":generation,
          "publishedAt":int(time.time()*1000),"rows":len(rows),"dbBytes":size,"dbSha256":sha(a.db),
          "gzipBytes":packed.stat().st_size,"gzipSha256":sha(packed),"catalogCommit":a.catalog_commit,
          "scanCommit":a.scan_commit,"buildCommit":a.build_commit}
(a.out/"catalog-manifest.json").write_bytes(json.dumps(manifest,sort_keys=True,separators=(",",":")).encode("utf-8"))
print(json.dumps(manifest,sort_keys=True))
