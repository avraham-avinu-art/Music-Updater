#!/usr/bin/env python3
"""Recover independently observed metadata from trusted build artifacts.

An unrelated UI or device regression must not discard verified file headers.
The archive and the candidate APK still have their own complete QA gates.
Only current public catalog identities can supply new measurements.
"""
import argparse
import collections
import gzip
import io
import json
import os
import pathlib
import re
import subprocess
import time
import unittest
import zipfile

SOURCES={"bot","news","nigun","shmil"}
METHODS={"whole-audio-packets","archive-file-metadata","audio-header","embedded-duration-tag","public-drive-viewer","verified-audio-header","content-range","provider-catalog-metadata","same-file-identity","full-file-bytes","full-decoded-audio"}
BRANCHES={"feature/catalog-search-archive","feature/weekly-catalog-distribution","main"}
LIMIT=64*1024*1024
NAME="file-details-20261203.json.gz"

def load_gzip(raw):
    with gzip.GzipFile(fileobj=io.BytesIO(raw)) as stream:
        data=stream.read(LIMIT+1)
    if len(data)>LIMIT:raise ValueError("Inventory exceeds limit")
    value=json.loads(data)
    if value.get("version")!=1:raise ValueError("Unsupported inventory")
    return value

def key(row):
    return (row.get("source"),row.get("id"),row.get("url"),row.get("revision",""))

def valid_time(row):
    t=row.get("checkedAt")
    return type(t) is int and 0<t<=int(time.time()*1000)+300000

def valid_observation(row):
    if row.get("method") not in METHODS:return False
    if any(type(row.get(k,0)) is not int for k in ("size","durationMs")):return False
    size,ms=row.get("size",0),row.get("durationMs",0)
    md5=row.get("md5","")
    date=row.get("date",0)
    date_evidence=row.get("fieldEvidence",{}).get("date")
    has_date=type(date) is int and 0<date<=int(time.time()*1000)+300000 and row.get("dateKind")=="drive-created" and isinstance(date_evidence,list) and len(date_evidence)==3 and date_evidence[0]==date and date_evidence[1]=="provider-catalog-metadata" and type(date_evidence[2]) is int and 0<date_evidence[2]<=row.get("checkedAt",0)
    return 0<=size<=64*1024**3 and 0<=ms<=86400000 and (size>0 or ms>0 or has_date) and isinstance(md5,str) and (not md5 or bool(re.fullmatch(r"[a-fA-F0-9]{32}",md5)))

def merge_observation(old,new):
    if old is None:return dict(new)
    older,newer=sorted((old,new),key=lambda x:x["checkedAt"])
    if (older.get("size") and newer.get("size") and older["size"]!=newer["size"]) or (older.get("md5") and newer.get("md5") and older["md5"].lower()!=newer["md5"].lower()):
        return dict(newer)
    merged={**older,**newer}
    for field in ("size","durationMs","md5","bitrateKbps","sampleRateHz","channels","codec","artist","album","title","date","dateKind","datePrecision","driveFileId"):
        if not newer.get(field) and older.get(field):merged[field]=older[field]
    evidence={}
    for observation in (older,newer):
        for field,record in observation.get("fieldEvidence",{}).items():
            if (field in ("size","durationMs","bitrateKbps","sampleRateHz","channels","date") and isinstance(record,list)
                    and len(record)==3 and record[0]==merged.get(field) and record[1] in METHODS
                    and type(record[2]) is int and 0<record[2]<=newer["checkedAt"]
                    and (field not in evidence or record[2]>=evidence[field][2])):
                evidence[field]=record
    if evidence:merged["fieldEvidence"]=evidence
    else:merged.pop("fieldEvidence",None)
    return merged

def merge(catalog,inventories):
    allowed={key(r) for r in catalog if r.get("source") in SOURCES and r.get("url") and r.get("id")}
    obs,attempts={},{}
    routed={(s,i,rev) for s,i,url,rev in allowed
            if s=="nigun" and url.startswith("https://nigun.pages.dev/dl/")}
    bot_routes={(s,i,rev) for s,i,url,rev in allowed if s=="bot" and url.startswith("https://shir-bot.ze-kal.top/song/")}
    for index,inventory in enumerate(inventories):
        # Preserve earlier public routes in the retained baseline only.
        # Do not accept any fresh measurements against an obsolete URL.
        eligible=allowed
        if index==0 and len(inventories)>1:
            eligible=allowed | {key(r) for r in inventory.get("observations",[])
                if (r.get("source"),r.get("id"),r.get("revision","")) in routed
                and str(r.get("url","")).startswith("https://nigun.pages.dev/d/")}
            # Retain the original key only. A serial is not a file identity.
            eligible.update(key(r) for r in inventory.get("observations",[])
                if (r.get("source"),r.get("id"),r.get("revision","")) in bot_routes
                and str(r.get("url","")).startswith("https://drive.usercontent.google.com/download?"))
        if inventory.get("version")!=1:raise ValueError("Invalid inventory version")
        for row in inventory.get("observations",[]):
            k=key(row)
            if k not in eligible or not valid_time(row) or not valid_observation(row):continue
            obs[k]=merge_observation(obs.get(k),row)
        for row in inventory.get("attempts",[]):
            k=key(row)
            if k not in allowed or not valid_time(row) or not isinstance(row.get("status"),str) or len(row["status"])>100:continue
            if k not in attempts or row["checkedAt"]>attempts[k]["checkedAt"]:attempts[k]=row
    return {"version":1,"observations":list(obs.values()),"attempts":list(attempts.values()),
            "audit":{"mergedInventories":len(inventories),"observations":dict(collections.Counter(x["source"] for x in obs.values()))}}

def gh(path):
    return subprocess.check_output(["gh","api",path],timeout=45)

def remote_inventories():
    repo=os.environ["GITHUB_REPOSITORY"]
    repository_id=int(os.environ["GITHUB_REPOSITORY_ID"])
    current=int(os.environ["GITHUB_RUN_ID"])
    all_artifacts=json.loads(gh(f"repos/{repo}/actions/artifacts?name=catalog-file-details&per_page=40"))["artifacts"]
    found=[]
    for a in sorted(all_artifacts,key=lambda x:x["created_at"],reverse=True):
        if len(found)>=16:break
        r=a.get("workflow_run") or {}
        if a.get("expired") or a.get("name")!="catalog-file-details" or not 0<a.get("size_in_bytes",0)<=LIMIT:continue
        if r.get("id")==current or r.get("repository_id")!=repository_id or r.get("head_repository_id")!=repository_id or r.get("head_branch") not in BRANCHES:continue
        # Confirm the original run is our known workflow, never an arbitrary
        # same-named artifact produced by a pull request or fork.
        run=json.loads(gh(f"repos/{repo}/actions/runs/{r['id']}"))
        if run.get("path")!=".github/workflows/catalog-debug.yml" or run.get("event") not in ("push","workflow_dispatch"):continue
        blob=gh(f"repos/{repo}/actions/artifacts/{a['id']}/zip")
        if len(blob)>LIMIT:raise ValueError("Artifact too large")
        with zipfile.ZipFile(io.BytesIO(blob)) as z:
            if z.namelist()!=[NAME] or z.getinfo(NAME).file_size>LIMIT:raise ValueError("Unexpected inventory artifact")
            found.append(load_gzip(z.read(NAME)))
        print("RECOVERED_FILE_INVENTORY",a["id"],len(found[-1].get("observations",[])))
    return found

class Tests(unittest.TestCase):
    def row(self,**kw):
        return dict({"source":"bot","id":"a","url":"https://example.invalid/a","revision":"1","checkedAt":10,"size":1234,"durationMs":9000,"md5":"","method":"verified-audio-header"},**kw)
    def test_merge_preserves_duration_and_new_sizes(self):
        old=self.row();new=self.row(checkedAt=20,durationMs=0,method="audio-header")
        catalog=[old,self.row(id="b")]
        result=merge(catalog,[{"version":1,"observations":[old]},{"version":1,"observations":[new,self.row(id="b"),self.row(id="private"),self.row(source="drive")]}])
        self.assertEqual(len(result["observations"]),2)
        self.assertEqual(result["observations"][0]["durationMs"],9000)
    def test_size_only_refresh_keeps_original_duration_evidence(self):
        old=self.row(fieldEvidence={"durationMs":[9000,"audio-header",10]})
        new=self.row(checkedAt=20,durationMs=0,fieldEvidence={"size":[1234,"content-range",20]})
        actual=merge_observation(old,new)["fieldEvidence"]
        self.assertEqual(actual,{"durationMs":[9000,"audio-header",10],"size":[1234,"content-range",20]})

    def test_changed_bytes_do_not_inherit_duration(self):
        self.assertEqual(merge_observation(self.row(),self.row(checkedAt=20,size=2000,durationMs=0))["durationMs"],0)
    def test_wrong_revision_and_invalid_metadata(self):
        result=merge([self.row()],[{"version":1,"observations":[self.row(revision="2"),self.row(size=-1),self.row(durationMs=86400001)]}])
        self.assertEqual(result["observations"],[])
    def test_previous_route_is_retained_but_not_updated(self):
        old=self.row(source="nigun",url="https://nigun.pages.dev/d/old/a.mp3")
        current=dict(old,url="https://nigun.pages.dev/dl/a/0/a.mp3")
        out=merge([current],[{"version":1,"observations":[old]},
            {"version":1,"observations":[dict(old,size=5000,checkedAt=20)]}])
        self.assertEqual(out["observations"][0]["size"],old["size"])
    def test_bot_route_preserves_only_prior_exact_key(self):
        old=self.row(source="bot",url="https://drive.usercontent.google.com/download?id=1234567890")
        new=dict(old,url="https://shir-bot.ze-kal.top/song/123/")
        out=merge([new],[{"version":1,"observations":[old]},
            {"version":1,"observations":[dict(old,size=5000,checkedAt=20)]}])
        self.assertEqual(out["observations"],[old])
    def test_newest_attempt_is_retained(self):
        data=merge([self.row()],[{"version":1,"attempts":[self.row(checkedAt=30,status="verified"),self.row(checkedAt=20,status="size-only")]}])
        self.assertEqual(data["attempts"][0]["checkedAt"],30)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--snapshot",type=pathlib.Path,default=pathlib.Path("catalog-seed/verified-live.json"))
    p.add_argument("--output",type=pathlib.Path,default=pathlib.Path("catalog-seed")/NAME)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--recover-ci",action="store_true")
    p.add_argument("--input",type=pathlib.Path,action="append",default=[])
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["inventory"],exit=True)
    else:
        catalog=json.loads(a.snapshot.read_bytes())["items"]
        inventories=[]
        if a.output.exists():inventories.append(load_gzip(a.output.read_bytes()))
        inventories.extend(load_gzip(x.read_bytes()) for x in a.input)
        if a.recover_ci:inventories.extend(remote_inventories())
        result=merge(catalog,inventories)
        # Preserve the cumulative inventory even if all sources are currently
        # unreachable. No fresh observation timestamps are fabricated.
        data=gzip.compress(json.dumps(result,ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0)
        a.output.parent.mkdir(parents=True,exist_ok=True)
        temp=a.output.with_suffix(".incoming");temp.write_bytes(data);temp.replace(a.output)
        print("CUMULATIVE_FILE_INVENTORY",json.dumps(result["audit"],sort_keys=True))
