#!/usr/bin/env python3
"""Retain actual packaged historical archives and recover exact public file sizes.
No media transfers, no new publication dates, no identity guessing.
"""
import argparse, collections, gzip, hashlib, io, json, pathlib, re, sqlite3, tempfile, time, unittest, zipfile
from urllib.parse import urlsplit, unquote, quote
from urllib.request import Request, build_opener, HTTPRedirectHandler
from urllib.error import HTTPError

SOURCE="b3a312e94109e6f825a492413ece0116b66b3d27"
RUN="48634466240"
LIMIT=64*1024**3
EXT=(".zip",".rar",".7z",".tar",".gz",".tgz",".bz2",".tbz",".tbz2",".xz",".txz",".zst",".tzst",".cab",".arj",".lzma",".lz4",".z")
def load(p):
    b=pathlib.Path(p).read_bytes()
    return json.loads(gzip.decompress(b) if str(p).endswith(".gz") else b)
def key(r):return (r["source"],r["id"])
def filekey(r):return (r["source"],r["url"],r.get("revision",""))
def size(r):return r.get("size",0) or r.get("sizeEstimate",0)
def archive_path(url):
    p=urlsplit(url)
    if p.scheme!="https" or p.hostname!="archive.org" or p.username or p.password or p.port not in (None,443) or p.query or p.fragment:return None
    a=unquote(p.path).split("/",3)
    if len(a)!=4 or a[1]!="download" or not re.fullmatch(r"[A-Za-z0-9_.-]{1,200}",a[2]) or a[2] in (".",".."):return None
    if not a[3].lower().endswith(EXT) or any(x in ("",".","..") for x in a[3].split("/")) or "\x00" in a[3]:return None
    return a[2],a[3]
def private(v):return str(v).lower() in ("1","true","yes")
def exact_bytes(meta,ident,name):
    info=meta.get("metadata",{})
    if info.get("identifier")!=ident or private(meta.get("is_dark")) or private(info.get("access-restricted-item")):return 0
    matches=[f for f in meta.get("files",[]) if f.get("name")==name]
    if len(matches)!=1 or private(matches[0].get("private")):return 0
    value=str(matches[0].get("size",""))
    return int(value) if value.isdigit() and 0<int(value)<=LIMIT else 0
class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
def public_meta(ident):
    url="https://archive.org/metadata/"+quote(ident,safe="")
    with build_opener(NoRedirect()).open(Request(url,headers={"Accept":"application/json","User-Agent":"MusicUpdater-Catalog/1.0"}),timeout=15) as res:
        raw=res.read(8*1024*1024+1)
        if len(raw)>8*1024*1024:raise ValueError("metadata too large")
        return json.loads(raw)
def seed(artifact):
    root=pathlib.Path(artifact)
    assert (root/"commit.txt").read_text().strip()==SOURCE
    live={key(r) for r in load(root/"catalog-inputs/verified-live.json.gz")["items"]}
    out=[]
    with tempfile.TemporaryDirectory() as td, zipfile.ZipFile(root/"Music-Updater-native-preview.apk") as apk:
        p=pathlib.Path(td,"db")
        p.write_bytes(apk.read("assets/catalog-ready-20261203.db"))
        with sqlite3.connect(p) as db:
            assert db.execute("PRAGMA quick_check").fetchone()==("ok",)
            for s,i,item,url,rev,n,est in db.execute("SELECT i.source,i.id,i.item,f.url,f.revision,f.size,f.estimate FROM items i LEFT JOIN catalog_file_info f USING(source,id)"):
                if (s,i) in live:continue
                r=json.loads(item)
                assert key(r)==(s,i) and s=="news" and r.get("mime")=="application/zip"
                assert r["url"].startswith("https://archive.org/") and r.get("date",0)>0
                if (url,rev)==(r["url"],r.get("revision","")):
                    if n:r["size"]=n
                    if est:r["sizeEstimate"]=est
                out.append({"row":r,"status":"known-size" if size(r) else "missing-size","retryAt":0})
    assert len(out)==17 and len({key(x["row"]) for x in out})==17
    return {"sourceCommit":SOURCE,"sourceRun":RUN,"records":out,"providerRetryAt":0,"requests":0}
def validate(c):
    assert c["sourceCommit"]==SOURCE and c["sourceRun"]==RUN
    records=c["records"]
    assert len(records)==17 and len({key(x["row"]) for x in records})==17
    for x in records:
        r=x["row"]
        assert r["source"]=="news" and r.get("mime")=="application/zip" and r.get("date",0)>0
        assert r["url"].startswith("https://archive.org/") and not r.get("durationMs")
        assert 0<=size(r)<=LIMIT
    return records
def scan(c,doc):
    rows={key(r):r for r in doc["items"]}
    now=int(time.time()*1000)
    requests=0
    for x in validate(c):
        r=x["row"]; prior=rows.get(key(r))
        if prior and filekey(prior)==filekey(r) and size(prior):
            x["status"]="already-in-catalog";continue
        if size(r):continue
        path=archive_path(r["url"])
        if path is None:
            x["status"]="generated-archive-size-unverified";continue
        if max(x.get("retryAt",0),c.get("providerRetryAt",0))>now:continue
        ident,name=path
        try:
            requests+=1
            meta=public_meta(ident)
            n=exact_bytes(meta,ident,name)
            if n:
                checked=int(time.time()*1000)
                r["size"]=n;r["sizeCheckedAt"]=checked
                r.setdefault("fileEvidence",{})["size"]=[n,"archive-file-metadata",checked]
                x.update(status="exact-public-file-size",retryAt=0,verifiedAt=checked)
            else:x.update(status="public-file-not-confirmed",retryAt=now+7*86400000)
        except HTTPError as e:
            x.update(status="http-"+str(e.code),retryAt=now+86400000)
            if e.code in (401,403,429,503) or e.headers.get("Retry-After"):
                retry=e.headers.get("Retry-After","")
                try:
                    import email.utils
                    deadline=now+int(retry)*1000 if retry.isdigit() else int(email.utils.parsedate_to_datetime(retry).timestamp()*1000)
                except (ValueError,TypeError,OverflowError):deadline=now+86400000
                c["providerRetryAt"]=max(now+3600000,deadline)
                break
        except (OSError,ValueError,TypeError,KeyError):
            x.update(status="metadata-unavailable",retryAt=now+86400000)
            c["providerRetryAt"]=now+3600000;break
        time.sleep(.5)
    c["requests"]=c.get("requests",0)+requests
    c["lastRunRequests"]=requests
    c["checkedAt"]=int(time.time()*1000)
    c["missingSize"]=sum(not size(x["row"]) and x["status"]!="already-in-catalog" for x in c["records"])
    return c
def merge(c,doc):
    existing={key(r):r for r in doc["items"]}
    assert len(existing)==len(doc["items"])
    files={filekey(r):key(r) for r in doc["items"]}
    counts=collections.Counter()
    for x in validate(c):
        r=x["row"];k=key(r);old=existing.get(k)
        if old is None:
            if filekey(r) in files:
                counts["existingFileAlias"]+=1;continue
            existing[k]=dict(r);files[filekey(r)]=k
            counts["retainedHistoricalRows"]+=1
            counts["newKnownSizes"]+=bool(size(r))
        elif filekey(old)!=filekey(r):
            counts["identityConflict"]+=1
        elif not size(old) and size(r):
            for f in ("size","sizeEstimate","sizeCheckedAt"):
                if r.get(f):old[f]=r[f]
            ev=r.get("fileEvidence",{}).get("size")
            if ev and ev[0]==old.get("size"):old.setdefault("fileEvidence",{})["size"]=ev
            counts["newKnownSizes"]+=1
    changed=bool(counts["retainedHistoricalRows"] or counts["newKnownSizes"])
    doc["items"]=list(existing.values())
    if changed:doc["retainedArchiveAudit"]={"sourceRun":RUN,"sourceCommit":SOURCE,"counts":dict(counts),"freshSourceVerification":False}
    return doc,dict(counts),changed
class Tests(unittest.TestCase):
    def test_identity(self):
        self.assertEqual(archive_path("https://archive.org/download/test/a%20b.zip"),("test","a b.zip"))
        self.assertIsNone(archive_path("https://archive.org/compress/test/formats=MP3.zip"))
        self.assertIsNone(archive_path("https://archive.org/download/test/../a.zip"))
        self.assertIsNone(archive_path("https://else.invalid/download/test/a.zip"))
    def test_exact_bytes(self):
        m={"metadata":{"identifier":"test"},"files":[{"name":"a.zip","size":"1234"},{"name":"b.zip","size":"42"}]}
        self.assertEqual(exact_bytes(m,"test","a.zip"),1234)
        self.assertEqual(exact_bytes(m,"test","A.zip"),0)
        self.assertEqual(exact_bytes(m,"other","a.zip"),0)
        m["files"][0]["private"]="true"
        self.assertEqual(exact_bytes(m,"test","a.zip"),0)
    def test_merge_only_missing(self):
        base={"source":"news","mime":"application/zip","date":100,"dateKind":"publication"}
        rec=[{"row":{**base,"id":str(i),"url":"https://archive.org/download/x/"+str(i)+".zip","size":1000}} for i in range(17)]
        c={"sourceCommit":SOURCE,"sourceRun":RUN,"records":rec}
        old={**rec[0]["row"],"size":900,"date":50}
        out,counts,changed=merge(c,{"items":[old]})
        self.assertEqual(out["items"][0]["size"],900);self.assertEqual(out["items"][0]["date"],50)
        self.assertEqual(len(out["items"]),17);self.assertEqual(counts["retainedHistoricalRows"],16)
        self.assertFalse(merge(c,out)[2])
if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("--self-test",action="store_true")
    p.add_argument("--artifact",type=pathlib.Path);p.add_argument("--checkpoint",type=pathlib.Path)
    p.add_argument("--catalog",type=pathlib.Path);p.add_argument("--merge-output",type=pathlib.Path)
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["retained-archive-recovery"])
    else:
        doc=load(a.catalog)
        if a.merge_output:
            doc,counts,changed=merge(load(a.checkpoint),doc)
            print(json.dumps({"changed":changed,"counts":counts}))
            if changed:a.merge_output.write_bytes(gzip.compress(json.dumps(doc,ensure_ascii=False,separators=(",",":")).encode(),mtime=0))
        else:
            c=load(a.checkpoint) if a.checkpoint.exists() else seed(a.artifact)
            scan(c,doc)
            a.checkpoint.write_text(json.dumps(c,ensure_ascii=False,indent=2)+"\n")
            print(json.dumps({"requests":c["lastRunRequests"],"missingSize":c["missingSize"],"statuses":dict(collections.Counter(x["status"] for x in c["records"]))}))
