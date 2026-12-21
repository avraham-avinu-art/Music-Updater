#!/usr/bin/env python3
"""Missing-only Drive size/date evidence and list import.

Only missing fields participate; known values are not rechecked. No audio
requests, player clicks, credentials or guessed timestamps.
"""
import argparse
import collections
import datetime
import gzip
import json
import pathlib
import re
import runpy
import subprocess
import time
import unittest
import urllib.parse
from zoneinfo import ZoneInfo

import requests
from bs4 import BeautifulSoup

UI=runpy.run_path("scripts/public-drive-details.py")
P,R,REC,ROOT=UI["P"],UI["R"],UI["REC"],UI["ROOT"]
STATE=ROOT/"public-drive-catalog-progress.json.gz"
REPORT=pathlib.Path("public-drive-catalog-report.json")
FIELDS=("source","id","url","revision")
ORDER=R["SOURCE_ORDER"]

def save(path,data):
    tmp=path.with_suffix(".incoming")
    tmp.write_bytes(gzip.compress(json.dumps(data,ensure_ascii=False,separators=(",",":"),sort_keys=True).encode(),compresslevel=9,mtime=0))
    tmp.replace(path)

def date_value(value):
    if not isinstance(value,str):return {}
    value=value.strip()
    if re.fullmatch(r"\d{4}-\d{2}-\d{2}",value):
        try:
            dt=datetime.date.fromisoformat(value)
            stamp=int(datetime.datetime.combine(dt,datetime.time(),ZoneInfo("Asia/Jerusalem")).timestamp()*1000)
            if 0<stamp<=int(time.time()*1000)+300000:
                return {"date":stamp,"datePrecision":"day","createdDayISO":dt.isoformat()}
        except ValueError:pass
    stamp=P["created"](value)
    if stamp:return {"date":stamp,"datePrecision":"timestamp"}
    stamp=UI["parse_created"](value)
    if stamp:return {"date":stamp,"datePrecision":"day","createdDayISO":datetime.datetime.fromtimestamp(stamp/1000,ZoneInfo("Asia/Jerusalem")).date().isoformat()}
    return {}

def explicit_date(body,ident):
    """Named fields for an identity-verified file. Keep modification separate.
    Creation and upload take priority over modification."""
    soup=BeautifulSoup(body,"html.parser")
    hits=[]
    for tag in soup.select('script[type="application/ld+json"]'):
        try:root=json.loads(tag.string or tag.get_text())
        except (ValueError,TypeError):continue
        nodes=root if isinstance(root,list) else [root]
        for node in nodes:
            if not isinstance(node,dict):continue
            if isinstance(node.get("@graph"),list):nodes=nodes+node["@graph"]
            urls=[node.get("@id"),node.get("url"),node.get("contentUrl")]
            if not any(isinstance(url,str) and P["identity"]({"url":url})==ident for url in urls):continue
            kinds=node.get("@type",[])
            if isinstance(kinds,str):kinds=[kinds]
            if not any(str(x).rsplit("/",1)[-1] in ("AudioObject","MediaObject","DigitalDocument") for x in kinds):continue
            for field in ("dateCreated","uploadDate","dateModified"):
                value=date_value(node.get(field))
                if value:hits.append({**value,"dateMethod":"public-labelled-"+field})
        # JSON-LD graph traversal is deliberately limited to named file objects.
        for node in (root.get("@graph",[]) if isinstance(root,dict) else []):
            if not isinstance(node,dict):continue
            if not any(isinstance(node.get(k),str) and P["identity"]({"url":node[k]})==ident for k in ("@id","url","contentUrl")):continue
            kinds=node.get("@type",[])
            if isinstance(kinds,str):kinds=[kinds]
            if not any(str(x).rsplit("/",1)[-1] in ("AudioObject","MediaObject","DigitalDocument") for x in kinds):continue
            for field in ("dateCreated","uploadDate","dateModified"):
                val=date_value(node.get(field))
                if val:hits.append({**val,"dateMethod":"public-labelled-"+field})
    # Plain HTML pairs are scoped to an identity-verified preview document.
    for label in soup.select("dt"):
        text=label.get_text(" ",strip=True)
        modified=bool(re.fullmatch(r"(?i)(?:modified|last modified|date modified|תאריך שינוי|שונה לאחרונה|תאריך שינוי אחרון)",text))
        if not modified and not re.fullmatch(UI["LABELS"]["created"],text):continue
        dd=label.find_next_sibling()
        if dd is not None and dd.name=="dd":
            val=date_value(dd.get_text(" ",strip=True))
            if val:hits.append({**val,"dateMethod":"public-labelled-dateModified" if modified else "public-visible-details"})
    primary=[h for h in hits if h["dateMethod"]!="public-labelled-dateModified"]
    if primary:hits=primary
    if not hits:return {}
    days={datetime.datetime.fromtimestamp(h["date"]/1000,ZoneInfo("Asia/Jerusalem")).date() for h in hits}
    times={h["date"] for h in hits if h["datePrecision"]=="timestamp"}
    if len(days)!=1 or len(times)>1:return {}
    if not primary:return {"verifiedDriveModified":hits[0]["date"]}
    return next((h for h in hits if h["datePrecision"]=="timestamp"),hits[0])

def fetch(client,ident):
    # Normal public preview HTML only. Never follow redirects to other URLs.
    with client.get(UI["public_file_url"](ident),stream=True,allow_redirects=False,timeout=(10,15)) as res:
        code=res.status_code
        if code in (401,403,429) or (code>=400 and res.headers.get("Retry-After")):
            return {},"metadata-provider-denial-http-"+str(code),R["retry_deadline"](res.headers.get("Retry-After"),int(time.time()*1000),3600)
        if code!=200:return {},"http-"+str(code),0
        if not res.headers.get("Content-Type","").lower().startswith("text/html"):return {},"not-html",0
        body=bytearray()
        for chunk in res.iter_content(16384):
            body.extend(chunk)
            if len(body)>P["LIMIT"]:return {},"metadata-limit",0
        raw=bytes(body)
        item=P["viewer_item"](raw,ident[0])
        if item is None:
            soup=BeautifulSoup(raw,"html.parser")
            for tag in soup(["script","style","template"]):tag.decompose()
            msg=soup.get_text(" ",strip=True).lower()
            if any(v in msg for v in ("too many users have viewed or downloaded","download quota exceeded","rate limit exceeded","too many requests","you need access","access denied","unusual traffic","verify you are human")):
                return {},"preview-access-denial",int(time.time()*1000)+6*3600000
            return {},"identity-not-verified",0
        size=P["ENRICH"]["drive_view_size"](raw,ident[0])
        data=explicit_date(raw,ident)
        if size:data.update(size=size,sizeMethod="public-drive-viewer")
        return data,"preview-verified",0

def transient_attempt(record):
    status=record.get("status","")
    return status.startswith("metadata-provider-denial") or status in ("preview-access-denial","request-error")


def first_pass_reviewed(record):
    return bool(record.get("checkedAt")) and not transient_attempt(record)


MISSING=runpy.run_path("scripts/missing-fields-policy.py")

def queue_for(entries,past,now,retry_missing):
    # An origin-wide denial or transport error is a deferred attempt, not a
    # completed review. Revisit only when the recorded retry deadline permits.
    # Preserve unvisited-first ordering; do not blindly retry every unavailable
    # date through the same method unless a new explicit retry pass is requested.
    def eligible(k):
        record=past.get(k,{})
        if not record.get("checkedAt"):return True
        if int(record.get("retryAt",0))>now:return False
        if transient_attempt(record):return True
        return retry_missing and not (record.get("sizeVerified") and record.get("dateVerified"))
    return sorted(((k,v) for k,v in entries.items() if eligible(k) and MISSING["missing"](v[0],v[2]) & {"size","date"}),
                  key=lambda x:(first_pass_reviewed(past.get(x[0],{})),
                                bool(past.get(x[0],{}).get("checkedAt")),
                                ORDER.index(x[1][0]["source"]),past.get(x[0],{}).get("checkedAt",0),x[0]))

def retain(k,ident,old,data,checked):
    size=data.get("size",0);date=data.get("date",0)
    if type(size) is not int or not 0<=size<=64*1024**3:return None,"invalid-size"
    if type(date) is not int or not 0<=date<=checked+300000:return None,"invalid-date"
    if size and old.get("size") and old["size"]!=size:return None,"size-conflict"
    modified=data.get("verifiedDriveModified",0)
    if type(modified) is not int or not 0<=modified<=checked:return None,"invalid-modification"
    if not size and not date and not modified:return None,"no-fields"
    if date and data.get("datePrecision") not in ("day","timestamp"):return None,"invalid-date-precision"
    obs={**dict(zip(FIELDS,k)),**old,"checkedAt":max(checked,old.get("checkedAt",0))}
    obs.setdefault("method","public-drive-viewer");obs.setdefault("md5","")
    evidence=dict(old.get("fieldEvidence",{}))
    if size and not old.get("size"):
        obs["size"]=size;evidence["size"]=[size,"public-drive-viewer",checked]
    if date:
        # One canonical day/date, preserving a more precise same-day timestamp.
        before=old.get("date",0) if old.get("dateKind")=="drive-created" else 0
        if before and old.get("datePrecision")!="day" and data["datePrecision"]=="day":
            old_day=datetime.datetime.fromtimestamp(before/1000,ZoneInfo("Asia/Jerusalem")).date()
            new_day=datetime.datetime.fromtimestamp(date/1000,ZoneInfo("Asia/Jerusalem")).date()
            if old_day!=new_day:return None,"date-conflict"
        else:
            if before and datetime.datetime.fromtimestamp(before/1000,ZoneInfo("Asia/Jerusalem")).date()!=datetime.datetime.fromtimestamp(date/1000,ZoneInfo("Asia/Jerusalem")).date():
                return None,"date-conflict"
            obs.update(date=date,dateKind="drive-created",datePrecision=data["datePrecision"],driveFileId=ident[0])
            evidence["date"]=[date,"provider-catalog-metadata",checked]
    if modified and not date and not old.get("date") and (obs.get("size") or obs.get("durationMs")):
        obs["verifiedDriveModified"]=modified
    obs["fieldEvidence"]=evidence
    return (obs,"retained") if REC["valid_observation"](obs) and REC["valid_time"](obs) else (None,"invalid-observation")

def main(limit,seconds,retry_missing,git_checkpoint,list_only=False):
    snapshot=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))
    inventory=REC["load_gzip"]((ROOT/REC["NAME"]).read_bytes())
    entries=R["catalog_entries"](snapshot,inventory)
    saved=REC["load_gzip"](STATE.read_bytes()) if STATE.is_file() else {"version":1,"records":[]}
    past={REC["key"](r):r for r in saved["records"] if REC["key"](r) in entries}
    prior=json.loads(pathlib.Path("fresh-scan-report.json").read_text())
    ui=json.loads(UI["OUT"].read_text()) if UI["OUT"].is_file() else {}
    previous=json.loads(REPORT.read_text()) if REPORT.is_file() else {}
    size_report=pathlib.Path("public-drive-size-report.json")
    size_prior=json.loads(size_report.read_text()) if size_report.is_file() else {}
    folder_path=pathlib.Path("public-drive-folder-report.json")
    folder_report=json.loads(folder_path.read_text()) if folder_path.is_file() else {}
    deadline=max(UI["metadata_deadline"](prior,ui),int(previous.get("metadataRetryAt",0)),int(size_prior.get("metadataRetryAt",0)),int(folder_report.get("metadataRetryAt",0)))
    now=int(time.time()*1000)
    queue=queue_for(entries,past,now,retry_missing)
    obs={REC["key"](r):r for r in inventory["observations"]}
    folder_verified=0
    for r in folder_report.get("records",[]):
        k=REC["key"](r)
        if k not in entries or r.get("selected") is not True or r.get("method") not in ("public-folder-details","public-folder-list"):continue
        _,ident,_=entries[k]
        if (r.get("driveFileId"),r.get("resourceKey",""))!=ident or not REC["valid_time"](r):continue
        old=obs.get(k,{})
        needs=MISSING["missing"](entries[k][0],old)
        values={field:r[field] for field in ("size","date","datePrecision") if field in r and (field in needs or field=="datePrecision" and "date" in needs)}
        value,status=retain(k,ident,old,values,r["checkedAt"])
        if value is None:continue
        obs[k]=value
        record=past.setdefault(k,dict(zip(FIELDS,k),driveFileId=ident[0],checkedAt=0))
        if r.get("date") and value.get("dateKind")=="drive-created":record["dateVerified"]=True
        if r.get("size") and value.get("size")==r["size"]:record["sizeVerified"]=True
        if record.get("dateVerified") and record.get("sizeVerified"):record["checkedAt"]=max(record.get("checkedAt",0),r["checkedAt"]);record["status"]="folder-details-verified"
        folder_verified+=1
    # The saved list-stage evidence may have filled fields just now.
    entries={k:(row,ident,obs.get(k,{})) for k,(row,ident,old) in entries.items()}
    queue=queue_for(entries,past,now,retry_missing)
    errors=collections.Counter()
    report={"mode":"missing-only-public-preview-size-and-date","mediaRequests":0,"accountRequired":False,
            "metadataRetryAt":deadline,"durationPhase":"deferred","requests":0,"status":"starting",
            "newSizes":0,"newDates":0,"skippedMetadataComplete":sum(not (MISSING["missing"](row,old)&{"size","date"}) for row,ident,old in entries.values()),
            "totalIdentities":len(entries),"eligibleAtStart":len(queue),"startedAt":now,"folderVerifiedRecords":folder_verified}
    last_save=time.monotonic()
    last_push=last_save
    def checkpoint(push=False):
        nonlocal last_push
        counts=collections.defaultdict(collections.Counter)
        for k,(row,ident,old) in entries.items():
            c=counts[row["source"]];c["total"]+=1
            r=past.get(k,{})
            o=obs.get(k,{})
            c["attempted"]+=bool(r.get("checkedAt"))
            c["reviewedFirstPass"]+=first_pass_reviewed(r)
            c["deferredFirstPass"]+=bool(r.get("checkedAt")) and not first_pass_reviewed(r)
            c["sizeVerifiedInPass"]+=bool(r.get("sizeVerified"))
            c["dateVerifiedInPass"]+=bool(r.get("dateVerified"))
            c["knownSize"]+=MISSING["known_size"](row,o)
            c["knownDriveDate"]+=MISSING["known_drive_upload"](row,o)
            c["knownDurationUnchanged"]+=MISSING["actual_duration"](row,o)
            c["missingSize"]+=not MISSING["known_size"](row,o)
            c["missingDriveDate"]+=not MISSING["known_drive_upload"](row,o)
            c["missingSizeOrDriveDate"]+=bool(MISSING["missing"](row,o)&{"size","date"})
            c["missingRequiredDate"]+=not MISSING["known_date"](row,o)
            c["missingUsableDate"]+=not MISSING["known_usable_date"](row,o)
            if r.get("status"):c["result_"+r["status"]]+=1
        report["bySource"]={s:dict(counts[s]) for s in ORDER if s in counts}
        report["attemptedTotal"]=sum(c["attempted"] for c in counts.values())
        report["verifiedSizesInPass"]=sum(c["sizeVerifiedInPass"] for c in counts.values())
        report["verifiedDatesInPass"]=sum(c["dateVerifiedInPass"] for c in counts.values())
        report["reviewedFirstPassTotal"]=sum(c["reviewedFirstPass"] for c in counts.values())
        report["remainingFirstPass"]=len(entries)-report["reviewedFirstPassTotal"]
        report["missingDriveDates"]=sum(c["missingDriveDate"] for c in counts.values())
        report["missingRequiredDates"]=sum(c["missingRequiredDate"] for c in counts.values())
        report["missingSizes"]=sum(c["missingSize"] for c in counts.values())
        report["missingSizeOrDriveDate"]=sum(c["missingSizeOrDriveDate"] for c in counts.values())
        report["firstPassComplete"]=report["reviewedFirstPassTotal"]==len(entries)
        report["metadataComplete"]=report["missingSizeOrDriveDate"]==0
        if report["status"] in ("first-pass-finished","no-eligible-identities") and not report["firstPassComplete"]:
            report["status"]="first-pass-awaiting-retry"
        if report["status"]=="first-pass-finished" and not report["metadataComplete"]:
            report["status"]="first-pass-reviewed-fields-unresolved"
        report["errors"]=dict(errors)
        report["updatedAt"]=int(time.time()*1000)
        inventory["observations"]=sorted(obs.values(),key=REC["key"])
        save(ROOT/REC["NAME"],inventory)
        save(STATE,{"version":1,"records":sorted(past.values(),key=REC["key"])})
        REPORT.write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")
        print("CATALOG_PROGRESS",json.dumps(report,sort_keys=True),flush=True)
        if push and git_checkpoint:
            paths=[str(ROOT/REC["NAME"]),str(STATE),str(REPORT),str(ROOT/"verified-live.json.gz")]
            for candidate in (UI["OUT"],folder_path,pathlib.Path("fresh-scan-report.json")):
                if candidate.is_file():paths.append(str(candidate))
            subprocess.run(["git","add",*paths],check=True)
            diff=subprocess.run(["git","diff","--cached","--quiet"])
            if diff.returncode==1:
                subprocess.run(["git","-c","user.name=github-actions","-c","user.email=github-actions@users.noreply.github.com","commit","-m","Checkpoint full public Drive date/size pass"],check=True)
                # Non-force push: never overwrite concurrent source changes.
                subprocess.run(["python3","scripts/push-scan-checkpoint.py"],check=True)
            elif diff.returncode!=0:raise RuntimeError("git diff failed")
            last_push=time.monotonic()
    if list_only:report["status"]="list-evidence-imported"
    elif now<deadline:report["status"]="metadata-provider-cooldown"
    elif not queue:report["status"]="no-eligible-identities"
    else:
        report["status"]="scanning"
        client=requests.Session()
        client.headers.update({"User-Agent":"Mozilla/5.0 MusicUpdater-CatalogMetadata/1.0","Accept":"text/html","Accept-Encoding":"identity"})
        stop=time.monotonic()+seconds
        try:
            for k,(row,ident,old) in queue:
                if report["requests"]>=limit or time.monotonic()>=stop:
                    report["status"]="checkpoint-budget";break
                report["requests"]+=1
                try:data,status,retry=fetch(client,ident)
                except requests.RequestException:data,status,retry={},"request-error",int(time.time()*1000)+3600000
                checked=int(time.time()*1000)
                prior_obs=obs.get(k,{})
                needs=MISSING["missing"](row,prior_obs)
                # Never write a known value again, even if it was incidentally displayed.
                data={field:data[field] for field in ("size","date","datePrecision","verifiedDriveModified") if field in data and (field in needs or field in ("datePrecision","verifiedDriveModified") and "date" in needs)}
                value,retained=retain(k,ident,prior_obs,data,checked)
                if value:
                    report["newSizes"]+=int(not prior_obs.get("size") and bool(value.get("size")))
                    report["newDates"]+=int(not MISSING["known_date"](row,prior_obs) and MISSING["known_date"](row,value))
                    obs[k]=value
                size_verified=bool(data.get("size") and value and value.get("size")==data["size"])
                date_verified=bool(value and (value.get("dateKind")=="drive-created" or value.get("verifiedDriveModified")))
                previous_record=past.get(k,{})
                record={**dict(zip(FIELDS,k)),"driveFileId":ident[0],"checkedAt":checked,
                        "status":retained if retained.endswith("conflict") else status,
                        "sizeVerified":bool(size_verified or previous_record.get("sizeVerified")),
                        "dateVerified":bool(date_verified or previous_record.get("dateVerified")),
                        "retryAt":retry or checked+(7 if status=="http-404" else 1)*86400000}
                if retained.endswith("conflict"):
                    record.update(sizeVerified=False,dateVerified=False)
                if status!="preview-verified" or retained.endswith("conflict"):errors[record["status"]]+=1
                past[k]=record
                if retry:report.update(status="metadata-provider-deferred",metadataRetryAt=retry);break
                if report["requests"]%50==0 or time.monotonic()-last_save>=120:
                    checkpoint(time.monotonic()-last_push>=600)
                    last_save=time.monotonic()
                # Single serial request stream; no parallelism or IP rotation.
                time.sleep(2)
            else:report["status"]="first-pass-finished"
        finally:client.close()
    checkpoint(True)

class Tests(unittest.TestCase):
    def test_pass_excludes_all_known_metadata(self):
        rows=[{"source":s,"id":str(i),"url":"https://drive.google.com/file/d/abcdefghij"+str(i)+"/view"} for i,s in enumerate(("bot","news","shmil","bot"))]
        entries={REC["key"](r):(r,("abcdefghij"+r["id"],""),{"size":123,"durationMs":456,"date":123,"dateKind":"drive-created"} if r["source"]=="bot" else {}) for r in rows}
        self.assertEqual([x[0][0] for x in queue_for(entries,{},1,False)],["news","shmil"])
        past={REC["key"](rows[1]):{"checkedAt":1,"retryAt":1000}}
        self.assertEqual(len(queue_for(entries,past,2,False)),1)
    def test_transient_attempt_is_not_completed_and_retries_only_when_due(self):
        rows=[{"source":"bot","id":str(i),"url":"https://drive.google.com/file/d/abcdefghij"+str(i)+"/view"} for i in range(4)]
        entries={REC["key"](r):(r,("abcdefghij"+r["id"],""),{}) for r in rows}
        keys=[REC["key"](r) for r in rows]
        past={keys[0]:{"checkedAt":1,"retryAt":50,"status":"metadata-provider-denial-http-403"},
              keys[1]:{"checkedAt":1,"retryAt":50,"status":"http-404"},
              keys[2]:{"checkedAt":1,"retryAt":100,"status":"request-error"}}
        self.assertFalse(first_pass_reviewed(past[keys[0]]))
        self.assertTrue(first_pass_reviewed(past[keys[1]]))
        self.assertFalse(first_pass_reviewed(past[keys[2]]))
        self.assertEqual([k for k,_ in queue_for(entries,past,49,False)],[keys[3]])
        self.assertEqual([k for k,_ in queue_for(entries,past,50,False)],[keys[3],keys[0]])
        self.assertEqual([k for k,_ in queue_for(entries,past,50,True)],[keys[3],keys[0],keys[1]])
    def test_preserve_audio_and_no_guessed_date(self):
        k=("bot","a","https://drive.google.com/file/d/abcdefghij/view","")
        old={"size":1234,"durationMs":321000,"checkedAt":10,"method":"full-decoded-audio"}
        r,status=retain(k,("abcdefghij",""),old,{"size":1234},20)
        self.assertEqual(r["durationMs"],321000);self.assertNotIn("date",r)
        self.assertEqual(retain(k,("abcdefghij",""),old,{"size":1235},20)[1],"size-conflict")
    def test_date_fields(self):
        ident=("abcdefghij","")
        mod=b'<dl><dt>Modified</dt><dd>Dec 3, 2025</dd></dl>'
        fallback=explicit_date(mod,ident)
        self.assertIn("verifiedDriveModified",fallback)
        self.assertNotIn("date",fallback)
        self.assertEqual(explicit_date(mod+b'<dl><dt>Created</dt><dd>Dec 1, 2025</dd></dl>',ident)["createdDayISO"],"2025-12-01")
        self.assertFalse(explicit_date(mod+mod.replace(b"Dec 3",b"Dec 4"),ident))
        d=explicit_date(b'<dl><dt>Created</dt><dd>Dec 3, 2025</dd></dl>',ident)
        self.assertEqual(d["createdDayISO"],"2025-12-03")
        self.assertEqual(d["datePrecision"],"day")
        self.assertEqual(explicit_date(b'<script type="application/ld+json">{"@type":"AudioObject","url":"https://drive.google.com/file/d/differentid/view","dateCreated":"2025-12-03"}</script>',ident),{})
        d2=explicit_date(b'<script type="application/ld+json">{"@type":"AudioObject","url":"https://drive.google.com/file/d/abcdefghij/view","uploadDate":"2025-12-03"}</script>',ident)
        self.assertEqual(d2["createdDayISO"],"2025-12-03")
        k=("bot","a","https://drive.google.com/file/d/abcdefghij/view","")
        r,status=retain(k,ident,{},d,int(time.time()*1000))
        self.assertEqual(status,"retained");self.assertEqual(r["dateKind"],"drive-created")
        self.assertNotIn("durationMs",r)
    def test_prior_date_preserved_in_inventory_merge(self):
        old={"method":"public-drive-viewer","checkedAt":20,"date":10,"dateKind":"drive-created","datePrecision":"day","fieldEvidence":{"date":[10,"provider-catalog-metadata",20]}}
        new={"method":"full-decoded-audio","checkedAt":30,"durationMs":1000,"size":20}
        merged=REC["merge_observation"](old,new)
        self.assertEqual(merged["date"],10);self.assertEqual(merged["fieldEvidence"]["date"],old["fieldEvidence"]["date"])

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--limit",type=int,default=20000)
    p.add_argument("--seconds",type=int,default=18000)
    p.add_argument("--retry-missing",action="store_true")
    p.add_argument("--git-checkpoint",action="store_true")
    p.add_argument("--list-only",action="store_true")
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["public-drive-catalog-scan"])
    else:main(max(1,min(30000,a.limit)),max(30,min(18600,a.seconds)),a.retry_missing,a.git_checkpoint,a.list_only)
