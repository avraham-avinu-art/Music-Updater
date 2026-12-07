#!/usr/bin/env python3
"""Collect verified bytes independently from the public Drive preview HTML."""
import argparse
import collections
import gzip
import json
import pathlib
import runpy
import time
import unittest
import requests
from bs4 import BeautifulSoup

UI=runpy.run_path("scripts/public-drive-details.py")
P,R,REC,ROOT=UI["P"],UI["R"],UI["REC"],UI["ROOT"]
STATE=ROOT/"public-drive-size-progress.json.gz"
REPORT=pathlib.Path("public-drive-size-report.json")

def save(path,data):
    tmp=path.with_suffix(".incoming")
    tmp.write_bytes(gzip.compress(json.dumps(data,ensure_ascii=False,separators=(",",":"),sort_keys=True).encode(),compresslevel=9,mtime=0))
    tmp.replace(path)

def queue_for(entries,active,past,now):
    return sorted(((k,v) for k,v in entries.items() if v[0]["source"] in active
                   and not v[2].get("size") and int(past.get(k,{}).get("retryAt",0))<=now),
                  key=lambda x:(R["SOURCE_ORDER"].index(x[1][0]["source"]),past.get(x[0],{}).get("checkedAt",0),x[0]))

def verified_size(k,old,size,checked):
    if not 0<size<=64*1024**3 or old.get("size"):return None
    obs={**dict(zip(("source","id","url","revision"),k)),**old,"size":size,"checkedAt":max(checked,old.get("checkedAt",0))}
    obs.setdefault("method","public-drive-viewer")
    obs.setdefault("md5","")
    obs["fieldEvidence"]={**old.get("fieldEvidence",{}),"size":[size,"public-drive-viewer",checked]}
    return obs if REC["valid_observation"](obs) and REC["valid_time"](obs) else None

def fetch(client,ident):
    # Request the public viewer document, never its audio URL.
    with client.get(UI["public_file_url"](ident),stream=True,allow_redirects=False,timeout=(10,15)) as res:
        code=res.status_code
        if code in (401,403,429) or (code>=400 and res.headers.get("Retry-After")):
            return 0,"metadata-provider-denial",R["retry_deadline"](res.headers.get("Retry-After"),int(time.time()*1000),3600)
        if code!=200:return 0,"http-"+str(code),0
        if not res.headers.get("Content-Type","").lower().startswith("text/html"):return 0,"not-html",0
        body=bytearray()
        for chunk in res.iter_content(16384):
            body.extend(chunk)
            if len(body)>P["LIMIT"]:return 0,"metadata-limit",0
        size=P["ENRICH"]["drive_view_size"](bytes(body),ident[0])
        if size:return size,"size-verified",0
        soup=BeautifulSoup(body,"html.parser")
        for tag in soup(["script","style","template"]):tag.decompose()
        msg=soup.get_text(" ",strip=True).lower()
        if any(v in msg for v in ("too many users have viewed or downloaded","download quota exceeded","rate limit exceeded","too many requests","you need access","access denied","unusual traffic","verify you are human")):
            return 0,"preview-access-denial",int(time.time()*1000)+6*3600000
        return 0,"no-verified-size",0

def main(limit):
    snapshot=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))
    inventory=REC["load_gzip"]((ROOT/REC["NAME"]).read_bytes())
    entries=R["catalog_entries"](snapshot,inventory)
    active=R["source_priority"](entries,snapshot,inventory)
    saved=REC["load_gzip"](STATE.read_bytes()) if STATE.is_file() else {"version":1,"records":[]}
    past={REC["key"](r):r for r in saved["records"] if REC["key"](r) in entries}
    ui=json.loads(UI["OUT"].read_text()) if UI["OUT"].is_file() else {}
    prior=json.loads(pathlib.Path("fresh-scan-report.json").read_text())
    previous=json.loads(REPORT.read_text()) if REPORT.is_file() else {}
    deadline=max(UI["metadata_deadline"](prior,ui),int(previous.get("metadataRetryAt",0)))
    report={"mode":"public-viewer-size-only","activeSources":sorted(active),"metadataRetryAt":deadline,"requests":0,"status":"testing"}
    counts=collections.defaultdict(collections.Counter)
    obs={REC["key"](r):r for r in inventory["observations"]}
    now=int(time.time()*1000)
    for row,ident,old in entries.values():
        c=counts[row["source"]];c["driveFiles"]+=1;c["sizeBefore"]+=bool(old.get("size"))
    queue=queue_for(entries,active,past,now)
    def checkpoint():
        for c in counts.values():c["sizeAfter"]=0
        for k,(row,_,old) in entries.items():counts[row["source"]]["sizeAfter"]+=bool(obs.get(k,{}).get("size"))
        report["bySource"]={s:dict(c) for s,c in counts.items()}
        report["missingEligibleAtStart"]=len(queue)
        inventory["observations"]=list(obs.values())
        save(ROOT/REC["NAME"],inventory)
        save(STATE,{"version":1,"records":list(past.values())})
        REPORT.write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")
    if now<deadline:report["status"]="metadata-provider-cooldown"
    else:
        client=requests.Session()
        client.headers.update({"User-Agent":"Mozilla/5.0 MusicUpdater-CatalogMetadata/1.0","Accept":"text/html","Accept-Encoding":"identity"})
        for k,(row,ident,old) in queue[:limit]:
            report["requests"]+=1
            c=counts[row["source"]]
            try:size,status,retry=fetch(client,ident)
            except requests.RequestException:size,status,retry=0,"request-error",int(time.time()*1000)+3600000
            checked=int(time.time()*1000)
            c[status]+=1
            r=verified_size(k,old,size,checked)
            if r:obs[k]=r;c["newSize"]+=1
            past[k]={**dict(zip(("source","id","url","revision"),k)),"checkedAt":checked,"status":status,
                     "retryAt":retry or (checked+7*86400000 if status=="http-404" else checked+86400000)}
            if retry:report.update(status="metadata-provider-deferred",metadataRetryAt=retry);break
            if report["requests"]%5==0:checkpoint()
            time.sleep(2)
        else:report["status"]="batch-finished"
        client.close()
    checkpoint()
    print(json.dumps(report,sort_keys=True))

class Tests(unittest.TestCase):
    def test_size_only_preserves_duration(self):
        k=("news","a","https://drive.google.com/file/d/abcdefghij/view","")
        r=verified_size(k,{"durationMs":321000,"checkedAt":10,"method":"full-decoded-audio"},12345,20)
        self.assertEqual(r["durationMs"],321000)
        self.assertEqual(r["fieldEvidence"]["size"],[12345,"public-drive-viewer",20])
        self.assertIsNone(verified_size(k,{"size":1234},12345,20))
        self.assertIsNone(verified_size(k,{},0,20))
    def test_source_priority_and_retry(self):
        rows=[{"source":s,"id":"a","url":"https://drive.google.com/file/d/abcdefghij/view"} for s in ("news","shmil","bot")]
        entries={REC["key"](r):(r,("abcdefghij",""),{}) for r in rows}
        past={REC["key"](rows[0]):{"retryAt":500}}
        self.assertEqual([x[0][0] for x in queue_for(entries,{"news","shmil"},past,100)],["shmil"])

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--limit",type=int,default=30)
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["public-drive-size-scan"])
    else:main(max(1,min(100,a.limit)))
