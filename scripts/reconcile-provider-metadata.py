#!/usr/bin/env python3
"""Reconcile missing exact file fields against the providers' published catalogues.
Never request blocked audio through a different endpoint or estimate duration from size.
"""
import collections
import gzip
import json
import pathlib
import re
import runpy
import sys
import time
import unittest
import urllib.parse
import urllib.request
import urllib.error

ROOT = pathlib.Path("catalog-seed")
recovery = runpy.run_path("scripts/recover-file-inventory.py")
enrich = runpy.run_path("scripts/enrich-catalog-file-info.py")
key = recovery["key"]
LIMIT = 32 * 1024 * 1024
METHOD = "provider-catalog-metadata"
BOT = "https://shir-bot.ze-kal.top/"
SHMIL = "https://music.newsupdates.click/"

def get(url):
    # Only these explicitly advertised, public catalogue documents are fetched.
    if url not in (BOT+"assets/data/all_songs.json", BOT+"assets/data/new_songs.json", SHMIL):
        raise ValueError("Unexpected provider document")
    opener = urllib.request.build_opener(enrich["NoRedirect"]())
    request = urllib.request.Request(url, headers={"User-Agent": "MusicUpdater-CatalogMetadata/1.0", "Accept-Encoding":"identity"})
    with opener.open(request, timeout=20) as response:
        if response.status != 200:
            raise ValueError("Provider document unavailable")
        data = response.read(LIMIT+1)
        if len(data) > LIMIT:
            raise ValueError("Provider document exceeds limit")
        return data.decode("utf-8")

def shmil_catalog(html):
    matches = list(re.finditer(r"(?m)^[\t ]*(?:let|const|var)\s+songsData\s*=\s*(?=\[)",html))
    if len(matches)!=1:
        raise ValueError("Ambiguous or missing catalogue declaration")
    result,end=json.JSONDecoder().raw_decode(html[matches[0].end():])
    if not isinstance(result,list) or not html[matches[0].end()+end:].lstrip().startswith(";"):
        raise ValueError("Unexpected catalogue expression")
    return result

def published_fields(raw):
    size = enrich["positive"](raw.get("sizeBytes", raw.get("size",0)))
    ms = enrich["positive"](raw.get("durationMs",raw.get("duration_ms",0)))
    if not ms:
        ms=enrich["duration"](raw.get("duration",""))
    result={}
    if 0 < size <= 64*1024**3:
        result["size"]=size
    if 0 < ms <= 86400000:
        result["durationMs"]=ms
    return result

def clean_url(value, base):
    if not isinstance(value,str) or not value.strip():
        return ""
    try:
        url=urllib.parse.urljoin(base,value.strip())
        p=urllib.parse.urlsplit(url)
        if p.scheme!="https" or p.username or p.password or p.port not in (None,443) or p.fragment:
            return ""
        return url
    except ValueError:
        return ""

def drive_identity(url):
    p=urllib.parse.urlsplit(url)
    if p.hostname not in ("drive.google.com","drive.usercontent.google.com","docs.google.com"):
        return None
    params=urllib.parse.parse_qs(p.query)
    ids=params.get("id",[])
    path=re.match(r"^/file/d/([A-Za-z0-9_-]+)/",p.path)
    if path:
        if ids and ids!=[path[1]]:return None
        ids=[path[1]]
    keys=params.get("resourcekey",[""])
    if len(ids)!=1 or len(keys)!=1 or not re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ids[0]):
        return None
    return ids[0], keys[0]

def same_file(row,raw):
    if row.get("revision") and row["revision"]!=str(raw.get("revision","")):
        return False
    if row["source"]=="bot":
        identifier=str(raw.get("driveId",""))
        return (row.get("driveId")==identifier and
                row["id"]=="s:"+str(raw.get("serial",identifier)) and
                drive_identity(row["url"])==(identifier,str(raw.get("resourceKey",""))))
    if row["source"]=="shmil":
        if row["id"]!="shmil:"+str(raw.get("id","")):
            return False
        for field in ("download_url","play_url"):
            url=clean_url(raw.get(field),SHMIL)
            if not url:continue
            # Use metadata only for the provider's first eligible audio file.
            p=urllib.parse.urlsplit(url)
            did=drive_identity(url)
            eligible=(did is not None and str(raw.get("title","")).lower().endswith((".mp3",".m4a",".aac",".flac",".wav",".ogg",".opus",".wma"))) or (
                p.hostname=="music.newsupdates.click" and urllib.parse.unquote(p.path).lower().endswith((".mp3",".m4a",".aac",".flac",".wav",".ogg",".opus",".wma")))
            if not eligible:continue
            return url==row["url"] or (did is not None and did==drive_identity(row["url"]))
    return False

def is_denied(status):
    return "quota" in status or "403" in status or "429" in status or "no-public-download" in status

def retry_due(attempt,now):
    status=attempt.get("status","")
    if is_denied(status):
        return False
    if "404" in status:
        return now-attempt.get("checkedAt",0)>=7*86400000
    return now-attempt.get("checkedAt",0)>=30*60000

def observation(row, values, method, checked):
    base=dict(zip(("source","id","url","revision"),key(row)))
    fields={k:[v,method,checked] for k,v in values.items() if k in ("size","durationMs") and v>0}
    return dict(base,**values,method=method,checkedAt=checked,fieldEvidence=fields)

def write(path,data):
    temp=path.with_suffix(".incoming")
    temp.write_bytes(gzip.compress(json.dumps(data,ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0))
    temp.replace(path)

def run(catalog_only=False):
    snap=ROOT/"verified-live.json.gz"
    target=ROOT/"file-details-20261203.json.gz"
    rows=json.loads(gzip.decompress(snap.read_bytes()))["items"]
    old=recovery["load_gzip"](target.read_bytes())
    known={key(r):r for r in old["observations"]}
    attempted={key(r):r for r in old["attempts"]}
    count=collections.defaultdict(collections.Counter)
    observations=[]
    attempts=[]
    documents={}
    for source,urls in (("bot",[BOT+"assets/data/all_songs.json",BOT+"assets/data/new_songs.json"]),("shmil",[SHMIL])):
        records=[]
        for url in urls:
            try:
                raw=get(url)
                parsed=json.loads(raw) if source=="bot" else shmil_catalog(raw)
                if not isinstance(parsed,list):raise ValueError("Expected a catalogue list")
                records.extend(x for x in parsed if isinstance(x,dict))
                count[source]["documents_ok"]+=1
            except urllib.error.HTTPError as error:
                count[source]["documents_failed"]+=1
                count[source]["http_"+str(error.code)]+=1
                if error.code in (401,403,429) or error.headers.get("Retry-After"):
                    count[source]["provider_denied"]+=1
                    break
            except (OSError,ValueError,UnicodeError):
                count[source]["documents_failed"]+=1
        indexed=collections.defaultdict(list)
        for raw in records:
            identifier=("s:"+str(raw.get("serial",raw.get("driveId","")))) if source=="bot" else "shmil:"+str(raw.get("id",""))
            indexed[identifier].append(raw)
        documents[source]=indexed
        count[source]["published_rows"]=len(records)
    for row in rows:
        source=row.get("source")
        if source not in recovery["SOURCES"] or not row.get("url") or not row.get("id"):continue
        k=key(row)
        prior=known.get(k,{})
        count[source]["rows"]+=1
        for field in ("size","durationMs"):
            count[source]["before_"+field]+=int(bool(prior.get(field)))
        if prior.get("size") and prior.get("durationMs"):continue
        if source not in documents:continue
        raw_records=documents[source].get(row["id"],[])
        matches=[published_fields(raw) for raw in raw_records if same_file(row,raw)]
        if not matches:
            if raw_records:count[source]["advertised_identity_changed"]+=1
            continue
        count[source]["exact_published_identity"]+=1
        fields={}
        for field in ("size","durationMs"):
            values={v[field] for v in matches if v.get(field)}
            if len(values)==1:
                value=next(iter(values))
                if prior.get(field) and prior[field]!=value:
                    fields={}
                    count[source]["conflicting_published_value"]+=1
                    break
                if not prior.get(field):fields[field]=value
        if fields:
            checked=int(time.time()*1000)
            observed=observation(row,fields,METHOD,checked)
            observations.append(observed)
            known[k]=recovery["merge_observation"](prior or None,observed)
            count[source]["provider_fields_recovered"]+=len(fields)
    client=None
    if not catalog_only:
        # Use a shared rate limiter for a small follow-up batch, not 64 parallel
        # jobs. Quota/permission denials are recorded and never circumvented.
        now=int(time.time()*1000)
        client=enrich["Client"](160,144)
        for source in ("news","nigun","shmil","bot"):
            candidates=[]
            for row in rows:
                if row.get("source")!=source or not row.get("url") or not row.get("id"):continue
                k=key(row)
                prior=known.get(k,{})
                if prior.get("size") and prior.get("durationMs"):continue
                if not retry_due(attempted.get(k,{}),now):
                    count[source]["deferred"]+=1
                    continue
                candidates.append(row)
            candidates.sort(key=lambda r:(bool(known.get(key(r),{}).get("size")),attempted.get(key(r),{}).get("checkedAt",0)))
            for row in candidates[:16]:
                k=key(row)
                try:
                    result,status=enrich["probe"](client,row)
                except enrich["RequestLimit"]:
                    break
                except enrich["HostPaused"]:
                    count[source]["paused"]+=1
                    break
                except (OSError,ValueError,RuntimeError):
                    result,status=None,"metadata-unavailable"
                checked=int(time.time()*1000)
                attempts.append(dict(zip(("source","id","url","revision"),k),status=status,checkedAt=checked))
                count[source]["retry_"+status]+=1
                if result:
                    method=result.pop("method")
                    observations.append(observation(row,result,method,checked))
                if is_denied(status):
                    break
    merged=recovery["merge"](rows,[old,{"version":1,"observations":observations,"attempts":attempts}])
    final={key(r):r for r in merged["observations"]}
    for row in rows:
        source=row.get("source")
        if source not in recovery["SOURCES"] or not row.get("url") or not row.get("id"):continue
        data=final.get(key(row),{})
        for field in ("size","durationMs"):
            count[source]["after_"+field]+=int(bool(data.get(field)))
    for source in count:
        if any(count[source]["after_"+field]<count[source]["before_"+field] for field in ("size","durationMs")):
            raise ValueError("Unexpected coverage loss: "+source)
    write(target,merged)
    report={"mode":"public-catalog-only" if catalog_only else "catalog-and-eligible-probes","sources":count,"requests":dict(client.requests) if client else {},"paused_hosts":sorted(client.paused) if client else [],"driveRequests":0 if catalog_only else None,"audioRequests":0 if catalog_only else None,"checkedAt":int(time.time()*1000)}
    pathlib.Path("provider-reconciliation-report.json").write_text(json.dumps(report,sort_keys=True,indent=2),encoding="utf-8")
    print(json.dumps(report,sort_keys=True,indent=2))

class Tests(unittest.TestCase):
    def test_exact_bot_identity(self):
        ident="AbCdEf0123456789"
        row=dict(source="bot",id="s:123",url="https://drive.usercontent.google.com/download?id="+ident,driveId=ident)
        raw=dict(serial=123,driveId=ident,durationMs=321000,sizeBytes=12345)
        self.assertTrue(same_file(row,raw))
        self.assertFalse(same_file(row,dict(raw,serial=124)))
        self.assertFalse(same_file(row,dict(raw,resourceKey="wrong")))
        self.assertEqual(published_fields(raw),{"size":12345,"durationMs":321000})
    def test_provider_fields_do_not_guess(self):
        self.assertEqual(published_fields({"file_size":"7.3 MB","bitrate":128}),{})
        self.assertEqual(published_fields({"duration":"3:21"}),{"durationMs":201000})
    def test_shmil_exact_url(self):
        row=dict(source="shmil",id="shmil:8",url=SHMIL+"song.mp3")
        self.assertTrue(same_file(row,{"id":8,"download_url":"song.mp3"}))
        self.assertFalse(same_file(row,{"id":8,"download_url":"other.mp3","play_url":"song.mp3"}))
    def test_catalog_literal_and_denials(self):
        self.assertEqual(shmil_catalog("const songsData = [{\"id\":1}];"),[{"id":1}])
        self.assertFalse(retry_due({"status":"drive-download-quota","checkedAt":0},10**15))
        self.assertFalse(retry_due({"status":"http-429","checkedAt":0},10**15))
        self.assertFalse(retry_due({"status":"http-404","checkedAt":0},600000))
        self.assertTrue(retry_due({"status":"http-502","checkedAt":0},2000000))

if __name__=="__main__":
    if "--self-test" in sys.argv:
        unittest.main(argv=[sys.argv[0]])
    else:
        run(catalog_only="--catalog-only" in sys.argv)
