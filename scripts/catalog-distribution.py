#!/usr/bin/env python3
"""Restore or publish the latest verified public catalog input. Git only, no provider access."""
import argparse
import gzip
import hashlib
import json
import os
import pathlib
import subprocess
import tempfile
import unittest
import shutil

BRANCH="refs/heads/catalog-data"
INPUTS=("verified-live.json.gz","file-details-20261203.json.gz")
FILES=("manifest.json","catalog.db.gz",*INPUTS)
SOURCES={"bot","news","nigun","shmil"}
LIMIT=256*1024*1024

def run(*args, **kw):
    return subprocess.run(["git",*args],check=True,stdout=subprocess.PIPE,**kw).stdout

def hash_file(path):
    h=hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda:stream.read(65536),b""):h.update(chunk)
    return {"bytes":path.stat().st_size,"sha256":h.hexdigest()}

def read_gzip_json(path):
    with gzip.open(path,"rb") as f:
        data=f.read(LIMIT+1)
    if len(data)>LIMIT:raise ValueError("Catalog input exceeds limit")
    return json.loads(data)

def validate_inputs(directory):
    m=json.loads((directory/"manifest.json").read_text(encoding="utf-8"))
    if m.get("formatVersion")!=1 or m.get("schemaVersion")!=4 or m.get("identityVersion")!="20261203-ready-v10":
        raise ValueError("Unsupported catalog distribution manifest")
    if set(m.get("inputFiles",{}))!=set(INPUTS):raise ValueError("Missing input fingerprints")
    for name in INPUTS:
        if hash_file(directory/name)!=m["inputFiles"][name]:raise ValueError("Catalog input hash mismatch: "+name)
    snapshot=read_gzip_json(directory/INPUTS[0])
    if snapshot.get("weeklyCheckedAt",0)!=m.get("weeklyCheckedAt",0):raise ValueError("Snapshot freshness mismatch")
    if snapshot.get("weeklySourceCheckedAt",{})!=m.get("sourceCheckedAt",{}):raise ValueError("Source freshness mismatch")
    if any(row.get("source") not in SOURCES or not row.get("id") for row in snapshot["items"]):
        raise ValueError("Unexpected public identity")
    if set(snapshot.get("weeklySourceCheckedAt",{}))-SOURCES:raise ValueError("Unexpected source")
    details=read_gzip_json(directory/INPUTS[1])
    if details.get("version")!=1:raise ValueError("Unsupported file inventory")
    return m,snapshot

def validate_package(directory):
    m,snapshot=validate_inputs(directory)
    if hash_file(directory/"catalog.db.gz")!={"bytes":m["compressedBytes"],"sha256":m["compressedSha256"]}:
        raise ValueError("Compressed database mismatch")
    if not 0<m["databaseBytes"]<=LIMIT:raise ValueError("Database length exceeds limit")
    h=hashlib.sha256();size=0
    with gzip.open(directory/"catalog.db.gz","rb") as f:
        for chunk in iter(lambda:f.read(65536),b""):
            size+=len(chunk)
            if size>m["databaseBytes"]:raise ValueError("Database exceeds manifest length")
            h.update(chunk)
    if size!=m["databaseBytes"] or h.hexdigest()!=m["databaseSha256"]:raise ValueError("Database checksum mismatch")
    return m,snapshot

def seal(directory):
    path=directory/"manifest.json"
    m=json.loads(path.read_text())
    m["inputFiles"]={name:hash_file(directory/name) for name in INPUTS}
    path.write_text(json.dumps(m,sort_keys=True,indent=2)+"\n",encoding="utf-8")
    validate_package(directory)

def remote_revision():
    r=subprocess.run(["git","ls-remote","--exit-code","origin",BRANCH],stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True)
    if r.returncode==2:return ""
    if r.returncode:raise RuntimeError("Cannot verify central catalog ref: "+r.stderr.strip())
    commit,ref=r.stdout.strip().split("\t")
    if ref!=BRANCH or len(commit)!=40:raise ValueError("Unexpected catalog ref")
    return commit

def fetch_data(revision,directory,names):
    run("fetch","--no-tags","--depth=1","origin",BRANCH)
    if run("rev-parse","FETCH_HEAD").decode().strip()!=revision:
        raise RuntimeError("Catalog changed during fetch; retry with a fresh checkout")
    for name in names:
        # Catalog data is a data-only Git tree, never executable source.
        data=run("show",revision+":"+name)
        if len(data)>LIMIT:raise ValueError("Catalog input too large")
        (directory/name).write_bytes(data)

def monotonic(previous,next_snapshot):
    if next_snapshot.get("weeklyCheckedAt",0)<previous.get("weeklyCheckedAt",0):raise ValueError("Catalog timestamp regression")
    old={(s["source"],s["id"]) for s in previous["items"]}
    new={(s["source"],s["id"]) for s in next_snapshot["items"]}
    if not old.issubset(new):raise ValueError("Catalog lost previous identities")
    for s,t in previous.get("weeklySourceCheckedAt",{}).items():
        if next_snapshot.get("weeklySourceCheckedAt",{}).get(s,0)<t:raise ValueError("Source timestamp regression")
    for s in previous["fullCatalog"]:
        old_time=previous.get("fullCatalogCheckedAt",{}).get(s,previous["checkedAt"])
        new_time=next_snapshot.get("fullCatalogCheckedAt",{}).get(s,next_snapshot["checkedAt"])
        if s not in next_snapshot["fullCatalog"] or new_time<old_time:raise ValueError("Full coverage regression")
    prior={(c["source"],c["from"],c["to"]):c.get("checkedAt",previous["checkedAt"]) for c in previous["coverage"]}
    new_periods={(c["source"],c["from"],c["to"]):c.get("checkedAt",next_snapshot["checkedAt"]) for c in next_snapshot["coverage"]}
    for key,t in prior.items():
        if new_periods.get(key,-1)<t:raise ValueError("Dated coverage regression")

def restore(seed,revision_file=None):
    rev=remote_revision()
    if rev:
        with tempfile.TemporaryDirectory() as directory:
            root=pathlib.Path(directory)
            fetch_data(rev,root,("manifest.json",*INPUTS))
            m,snapshot=validate_inputs(root)
            if (seed/INPUTS[0]).exists():
                monotonic(read_gzip_json(seed/INPUTS[0]),snapshot)
            seed.mkdir(parents=True,exist_ok=True)
            for name in INPUTS:
                tmp=seed/(name+".incoming")
                shutil.copyfile(root/name,tmp);os.replace(tmp,seed/name)
            # A previously unpacked input must not take precedence over the
            # newer central gzip. Gradle will decompress it if necessary.
            (seed/"verified-live.json").unlink(missing_ok=True)
            print("CENTRAL_CATALOG",rev,"checkedAt",m["weeklyCheckedAt"])
    else:
        if not all((seed/name).is_file() for name in INPUTS):raise ValueError("Missing retained initial inputs")
        print("CENTRAL_CATALOG not published; using committed verified seed")
    if revision_file:revision_file.write_text(rev+"\n",encoding="ascii")

def publish(directory):
    manifest,snapshot=validate_package(directory)
    expected=(directory/"base-revision.txt").read_text().strip()
    if manifest["weeklyCheckedAt"]<=0 or not any(s=="verified" for s in manifest["sourceStatus"].values()):
        raise ValueError("No new verified daily observation")
    rev=remote_revision()
    if rev!=expected:raise RuntimeError("Central catalog advanced during build; do not publish an older snapshot")
    if rev:
        with tempfile.TemporaryDirectory() as directory_old:
            old=pathlib.Path(directory_old)
            fetch_data(rev,old,("manifest.json",*INPUTS))
            _,previous=validate_inputs(old);monotonic(previous,snapshot)
            if snapshot["weeklyCheckedAt"]<=previous.get("weeklyCheckedAt",0):raise ValueError("No newer daily snapshot")
    entries=[]
    for name in sorted(FILES):
        oid=run("hash-object","-w",str(directory/name)).decode().strip()
        entries.append("100644 blob "+oid+"\t"+name+"\n")
    tree=run("mktree",input="".join(entries).encode()).decode().strip()
    args=["-c","user.name=github-actions[bot]","-c","user.email=41898282+github-actions[bot]@users.noreply.github.com","commit-tree",tree]
    if rev:args+=["-p",rev]
    args+=["-m","Publish verified daily public catalog"]
    commit=run(*args).decode().strip()
    # Normal fast-forward push; no force. A concurrent newer publication wins.
    run("push","origin",commit+":"+BRANCH)
    print("PUBLISHED_CATALOG",commit,manifest["weeklyCheckedAt"])

class DistributionTests(unittest.TestCase):
    def test_coverage_and_identity_cannot_regress(self):
        old={"checkedAt":10,"items":[{"source":"bot","id":"a"}],"coverage":[{"source":"bot","from":1,"to":2}],"fullCatalog":["bot"]}
        next_snapshot=json.loads(json.dumps(old))
        monotonic(old,next_snapshot)
        next_snapshot["items"]=[]
        with self.assertRaises(ValueError):monotonic(old,next_snapshot)
        next_snapshot=json.loads(json.dumps(old));next_snapshot["coverage"][0]["checkedAt"]=9
        with self.assertRaises(ValueError):monotonic(old,next_snapshot)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("action",choices=("restore","seal","publish","self-test"))
    p.add_argument("--seed",type=pathlib.Path,default=pathlib.Path("catalog-seed"))
    p.add_argument("--package",type=pathlib.Path,default=pathlib.Path("weekly"))
    p.add_argument("--revision-file",type=pathlib.Path)
    a=p.parse_args()
    if a.action=="restore":restore(a.seed,a.revision_file)
    elif a.action=="seal":seal(a.package)
    elif a.action=="publish":publish(a.package)
    else:unittest.main(argv=["catalog-distribution"],exit=True)
