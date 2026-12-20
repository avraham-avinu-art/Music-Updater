#!/usr/bin/env python3
"""Validate the entire retained live snapshot and exact new SQLite membership."""
import argparse, collections, gzip, hashlib, json, pathlib, runpy, sqlite3, time
excluded=runpy.run_path(str(pathlib.Path(__file__).with_name("catalog-review-policy.py")))["excluded"]
p=argparse.ArgumentParser()
p.add_argument("--prior",required=True,type=pathlib.Path)
p.add_argument("--snapshot",required=True,type=pathlib.Path)
p.add_argument("--db",required=True,type=pathlib.Path)
p.add_argument("--report",required=True,type=pathlib.Path)
a=p.parse_args()
def load(path):
    raw=path.read_bytes()
    return json.loads(gzip.decompress(raw) if path.suffix==".gz" else raw)
def rows(doc):
    result={}
    for row in doc["items"]:
        k=(row["source"],row["id"])
        if k[0] not in ("news","nigun","shmil","bot") or not k[1] or k in result or not row.get("url"):
            raise ValueError("Invalid or repeated identity")
        result[k]=row
    return result
old=rows(load(a.prior)); doc=load(a.snapshot); new=rows(doc)
if any(not excluded(old[k]) for k in old.keys()-new.keys()):raise ValueError("Retained catalog lost unapproved identities")
db=sqlite3.connect(a.db)
if db.execute("pragma quick_check").fetchone()!=("ok",):raise ValueError("Invalid SQLite")
packaged=set(db.execute("select source,id from items"))
if any(not excluded(new[k]) for k in new.keys()-packaged):raise ValueError("Live rows missing from SQLite")
if any(k in packaged for k,r in new.items() if excluded(r)):raise ValueError("Reviewed exclusion returned to SQLite")
if db.execute("select count(*) from items i left join catalog_duplicate_index d using(source,id) where d.id is null").fetchone()[0]:
    raise ValueError("Duplicate index incomplete")
counts=collections.Counter(k[0] for k in new)
added=collections.Counter(k[0] for k in new.keys()-old.keys())
audit=doc.get("weeklyAudit",{})
if not all(s in audit for s in ("news","nigun","shmil","bot")):raise ValueError("Missing refresh audit")
report={"snapshotSha256":hashlib.sha256(a.snapshot.read_bytes()).hexdigest(),"previousRows":len(old),"rows":len(new),"added":len(new.keys()-old.keys()),"bySource":{s:{"rows":counts[s],"newRows":added[s],"refresh":audit[s].get("status"),"lastVerifiedAt":doc.get("weeklySourceCheckedAt",{}).get(s,0),"retryAt":audit[s].get("retryAt",0)} for s in ("news","nigun","shmil","bot")},"sqliteRows":len(packaged),"allSourcesVerified":all(audit[s].get("status")=="verified" for s in audit),"checkedAt":doc.get("weeklyCheckedAt",0),"reviewedRemoved":len(old.keys()-new.keys()),"reviewedCleanupAudit":doc.get("reviewedCleanupAudit",{})}
# Compare the same retained identities so new uploads cannot hide losses.
for source, summary in report["bySource"].items():
    retained=[k for k in old if k[0]==source and k in new and not excluded(new[k])]
    summary["retainedFields"]={}
    for field in ("durationMs","date","size","artist","title"):
        def present(row):
            value=row.get(field)
            if field in ("artist","title"): return bool(str(value or "").strip())
            return isinstance(value,(int,float)) and value>0
        lost=sum(present(old[k]) and not present(new[k]) for k in retained)
        gained=sum(not present(old[k]) and present(new[k]) for k in retained)
        summary["retainedFields"][field]={"lost":lost,"gained":gained}
        if lost:
            print(f"::warning title=Catalog coverage::{source} lost {field} for {lost} retained rows")
a.report.write_text(json.dumps(report,ensure_ascii=False,indent=2,sort_keys=True)+"\n")
print(json.dumps(report,sort_keys=True))
