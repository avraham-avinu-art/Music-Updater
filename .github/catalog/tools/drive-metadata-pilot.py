#!/usr/bin/env python3
"""Read-only pilot of public Drive metadata; never downloads audio.
Do not infer date semantics from a positional value that resembles a date.
Only the exact public identity is inspected, with bounded requests.
"""
import collections
import datetime
import gzip
import json
import os
import pathlib
import re
import runpy
import time
import urllib.parse
import unittest
import sys
import requests

REC=runpy.run_path("scripts/recover-file-inventory.py")
ENRICH=runpy.run_path("scripts/enrich-catalog-file-info.py")
ROOT=pathlib.Path("catalog-seed")
SOURCES=("news","nigun","shmil","bot")
LIMIT=512*1024
FIELDS="id,mimeType,size,createdTime,trashed,md5Checksum,videoMediaMetadata(durationMillis)"

def identity(row):
    p=urllib.parse.urlsplit(row.get("url",""))
    if p.scheme!="https" or p.hostname not in ("drive.google.com","drive.usercontent.google.com","docs.google.com") or p.username or p.password or p.port not in (None,443):
        return None
    q=urllib.parse.parse_qs(p.query)
    ids=q.get("id",[])
    m=re.fullmatch(r"/file/d/([A-Za-z0-9_-]{10,200})(?:/view)?/?",p.path)
    if m:
        if ids and ids!=[m[1]]:return None
        ids=[m[1]]
    if len(ids)!=1 or not re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ids[0]):return None
    if row.get("driveId") and row["driveId"]!=ids[0]:return None
    keys=q.get("resourcekey",[])
    if len(keys)>1:return None
    key=keys[0] if keys else row.get("resourceKey","")
    if row.get("resourceKey") and row["resourceKey"]!=key:return None
    if key and not re.fullmatch(r"[A-Za-z0-9_-]{1,200}",key):return None
    return ids[0],key

def positive(value,max_value):
    if type(value) not in (str,int) or not re.fullmatch(r"[0-9]{1,15}",str(value)):return 0
    n=int(value)
    return n if 0<n<=max_value else 0

def created(value):
    if not isinstance(value,str) or not re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)",value):return 0
    try:
        n=round(datetime.datetime.fromisoformat(value.replace("Z","+00:00")).timestamp()*1000)
        return n if 0<n<=int(time.time()*1000)+300000 else 0
    except (ValueError,OverflowError,OSError):return 0

def named(data,file_id):
    if not isinstance(data,dict) or data.get("id")!=file_id or data.get("trashed") is True or not str(data.get("mimeType","")).startswith("audio/"):return {}
    result={}
    size=positive(data.get("size"),64*1024**3)
    date=created(data.get("createdTime"))
    if size:result["size"]=size
    if date:result["date"]=date
    md5=data.get("md5Checksum","")
    if isinstance(md5,str) and re.fullmatch(r"[0-9a-fA-F]{32}",md5):result["md5"]=md5.lower()
    # This field is documented for video, not guaranteed on audio.
    # Pilot only: verify against independent measurements before adoption.
    for k in ("audioMediaMetadata","videoMediaMetadata"):
        meta=data.get(k)
        if isinstance(meta,dict):
            ms=positive(meta.get("durationMillis"),86400000)
            if ms:result["providerDurationMs"]=ms;result["durationField"]=k+".durationMillis";break
    return result

def viewer_item(page,file_id):
    m=re.search(rb"\bitemJson:\s*(?=\[)",page)
    if not m:return None
    try:
        item=json.JSONDecoder().raw_decode(page[m.end():].decode("utf-8"))[0]
        if isinstance(item,list) and len(item)>34 and item[34][2]==[file_id] and isinstance(item[11],str) and item[11].startswith("audio/"):return item
    except (ValueError,IndexError,TypeError,KeyError):pass
    return None

def walk(value,path=()):
    if isinstance(value,list):
        for i,v in enumerate(value):yield from walk(v,path+(str(i),))
    elif isinstance(value,dict):
        for k,v in value.items():
            if isinstance(k,str) and re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]{0,60}",k):yield from walk(v,path+(k,))
    else:yield ".".join(path),value

def candidates(item,known):
    out=collections.defaultdict(list)
    for path,value in walk(item):
        n=positive(value,10**14)
        if n and n==known.get("size"):out["sizeMatches"].append(path)
        ms=known.get("durationMs",0)
        if ms and n and abs(n-ms)<=1000:out["durationMillisMatches"].append(path)
        if ms and n and abs(n*1000-ms)<=1000:out["durationSecondsMatches"].append(path)
        if created(value) or (946684800000<=n<=int(time.time()*1000)+300000):out["unclassifiedDateCandidates"].append(path)
    return {k:sorted(set(v)) for k,v in out.items()}

def request(client,url,params,headers,expected):
    # No redirects to media, login pages or other endpoints.
    with client.get(url,params=params,headers=headers,stream=True,allow_redirects=False,timeout=(10,15)) as r:
        if r.status_code in (403,429) or (r.status_code>=400 and r.headers.get("Retry-After")):
            return r.status_code,None,True
        if r.status_code!=200:return r.status_code,None,False
        if not r.headers.get("Content-Type","").lower().startswith(expected):return "wrong-content-type",None,False
        result=bytearray()
        for chunk in r.iter_content(16384):
            result.extend(chunk)
            if len(result)>LIMIT:return "metadata-limit",None,False
        return 200,bytes(result),False

def main():
    snap=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))
    inventory=REC["load_gzip"]((ROOT/REC["NAME"]).read_bytes())
    known={REC["key"](r):r for r in inventory["observations"]}
    rows=collections.defaultdict(list)
    for row in snap["items"]:
        ident=identity(row)
        if ident and row.get("source") in SOURCES:rows[row["source"]].append((row,ident,known.get(REC["key"](row),{})))
    report={"scope":"Metadata only; no audio bytes, no positional fields accepted as dates","apiConfigured":bool(os.environ.get("DRIVE_METADATA_API_KEY")),"sources":{}}
    client=requests.Session()
    client.headers.update({"User-Agent":"MusicUpdater-CatalogMetadata/1.0","Accept-Encoding":"identity"})
    api_key=os.environ.get("DRIVE_METADATA_API_KEY","")
    stop_viewer=False;stop_api=False
    for source in SOURCES:
        entries=rows[source]
        measured=sorted((x for x in entries if x[2].get("size") and x[2].get("durationMs")),key=lambda x:x[2]["durationMs"])
        missing=[x for x in entries if not x[2].get("size") or not x[2].get("durationMs")]
        # Diverse independently measured durations, plus two unresolved files.
        sample=[measured[i] for i in sorted({int((len(measured)-1)*f) for f in (0,.25,.5,.75,1)})] if measured else []
        sample+=missing[:2]
        summary={"driveIdentities":len(entries),"samples":[]}
        report["sources"][source]=summary
        for row,(fid,key),old in sample:
            rec={"hasSize":bool(old.get("size")),"hasDuration":bool(old.get("durationMs")),"hasSourceDate":bool(row.get("date"))}
            summary["samples"].append(rec)
            headers={"X-Goog-Drive-Resource-Keys":fid+"/"+key} if key else {}
            if api_key and not stop_api:
                try:
                    code,data,stop_api=request(client,"https://www.googleapis.com/drive/v3/files/"+fid,{"fields":FIELDS,"key":api_key},headers,"application/json")
                    rec["apiStatus"]=code
                    if data:
                        val=named(json.loads(data),fid)
                        rec["apiFields"]=sorted(val)
                        if "size" in val:rec["apiSizeMatches"]=val["size"]==old.get("size")
                        if "providerDurationMs" in val and old.get("durationMs"):rec["apiDurationDifferenceMs"]=val["providerDurationMs"]-old["durationMs"]
                        if "date" in val:rec["apiDateAvailable"]=True
                except (requests.RequestException,ValueError):rec["apiStatus"]="request-or-parse-error";stop_api=True
                time.sleep(2)
            if stop_viewer:continue
            try:
                code,data,stop_viewer=request(client,"https://drive.google.com/file/d/"+fid+"/view",{"resourcekey":key} if key else {},headers,"text/html")
                rec["viewerStatus"]=code
                if data:
                    item=viewer_item(data,fid)
                    rec["identityVerified"]=item is not None
                    if item is not None:
                        rec["viewerSizeMatches"]=bool(old.get("size")) and ENRICH["drive_view_size"](data,fid)==old["size"]
                        rec["structuralCandidates"]=candidates(item,old)
            except (requests.RequestException,ValueError):rec["viewerStatus"]="request-or-parse-error";stop_viewer=True
            time.sleep(2)
    pathlib.Path("drive-metadata-pilot.json").write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")
    print(json.dumps(report,sort_keys=True))

class Tests(unittest.TestCase):
    def test_one_date_and_identity(self):
        d={"id":"abcdef123456","mimeType":"audio/mpeg","size":"12345","createdTime":"2026-12-03T12:00:00Z","modifiedTime":"2026-12-04T12:00:00Z"}
        result=named(d,d["id"])
        self.assertEqual(set(result),{"size","date"})
        self.assertEqual(result["date"],1796299200000)
        self.assertEqual(named(d,"another"),{})
        self.assertEqual(named(dict(d,mimeType="text/html"),d["id"]),{})
    def test_unclassified_dates_not_accepted(self):
        self.assertEqual(candidates([1796299200000,198000,12345],{"durationMs":198000,"size":12345}),{"unclassifiedDateCandidates":["0"],"durationMillisMatches":["1"],"sizeMatches":["2"]})
    def test_resource_key(self):
        self.assertEqual(identity({"url":"https://drive.google.com/file/d/abcdef123456/view?resourcekey=abc"}),("abcdef123456","abc"))
        self.assertIsNone(identity({"url":"https://drive.google.com/file/d/abcdef123456/view","driveId":"wrong"}))

if __name__=="__main__":
    if "--self-test" in sys.argv:unittest.main(argv=["drive-metadata-pilot"])
    else:main()
