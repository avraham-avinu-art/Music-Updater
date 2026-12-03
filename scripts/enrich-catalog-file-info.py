#!/usr/bin/env python3
"""Build-host only. Read public file metadata and HEAD response headers, never audio bodies.
Bound requests and time, honor rate-limit/denial responses, retain verified observations."""
import argparse
import collections
import concurrent.futures
import gzip
import json
import pathlib
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

SOURCES = ("bot", "news", "nigun", "shmil")
HOSTS = {"archive.org", "nigun.pages.dev", "music.newsupdates.click",
         "drive.google.com", "drive.usercontent.google.com", "docs.google.com",
         "googleusercontent.com"}
MAX_BYTES = 2 * 1024 * 1024
POSITIVE = re.compile(r"^[0-9]{1,15}$")
CHECKSUM = re.compile(r"^[0-9a-fA-F]{32}$")
def safe_url(url):
    p = urllib.parse.urlsplit(url)
    host = p.hostname or ""
    if (p.scheme != "https" or p.username or p.password or p.port not in (None,443)
        or not (host in HOSTS or host.endswith(".archive.org") or host.endswith(".googleusercontent.com"))):
        raise ValueError("unsupported-origin")
    return p
def positive(value):
    v = str(value)
    return int(v) if POSITIVE.fullmatch(v) and int(v)>0 else 0
def duration(value):
    try:
        parts = str(value).split(":")
        if len(parts)>3:return 0
        seconds = 0
        for part in parts:seconds=seconds*60+float(part)
        return round(seconds*1000) if 0<seconds<=86400 else 0
    except (ValueError,OverflowError):return 0
def head_length(headers,status):
    mime=headers.get("Content-Type","").split(";",1)[0].strip().lower()
    encoding=headers.get("Content-Encoding","").strip().lower()
    if status != 200 or encoding not in ("","identity"):return 0
    if not (mime.startswith("audio/") or mime in ("application/octet-stream","application/ogg","application/x-flac")):return 0
    return positive(headers.get("Content-Length",""))
def archive_file(data,filename):
    rows=data.get("result") if isinstance(data,dict) else None
    if not isinstance(rows,list):return None
    for row in rows:
        if not isinstance(row,dict) or row.get("name")!=filename:continue
        size=positive(row.get("size",""))
        if not size:return None
        md5=str(row.get("md5",""))
        return {"size":size,"md5":md5.lower() if CHECKSUM.fullmatch(md5) else "",
                "durationMs":duration(row.get("length","")),"method":"archive-file-metadata"}
    return None
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
class HostPaused(Exception):pass
class RequestLimit(Exception):pass
class Client:
    def __init__(self,seconds,max_requests):
        self.deadline=time.monotonic()+seconds
        self.max_requests=max_requests
        self.lock=threading.Lock()
        self.next_at={}
        self.paused=set()
        self.requests=collections.Counter()
        self.opener=urllib.request.build_opener(NoRedirect())
    def request(self,url,method):
        for hop in range(5):
            host=safe_url(url).hostname
            with self.lock:
                if host in self.paused:raise HostPaused()
                if sum(self.requests.values())>=self.max_requests:raise RequestLimit()
                slot=max(time.monotonic(),self.next_at.get(host,0))
                if slot>=self.deadline:raise RequestLimit()
                self.next_at[host]=slot+0.8
                self.requests[host]+=1
            time.sleep(max(0,slot-time.monotonic()))
            remaining=self.deadline-time.monotonic()
            if remaining<=0:raise RequestLimit()
            request=urllib.request.Request(url,method=method,headers={"User-Agent":"MusicUpdater-CatalogMetadata/1.0",
                "Accept":"application/json" if method=="GET" else "audio/*,application/octet-stream",
                "Accept-Encoding":"identity"})
            try:
                response=self.opener.open(request,timeout=min(8,remaining))
            except urllib.error.HTTPError as error:
                response=error
            with response:
                status=response.code
                if status in (301,302,303,307,308):
                    location=response.headers.get("Location","")
                    if not location:raise ValueError("empty-redirect")
                    url=urllib.parse.urljoin(url,location);safe_url(url);continue
                if status in (403,429,503):
                    with self.lock:self.paused.add(host)
                if status!=200:return status,response.headers,None
                # GET is used solely for Archive.org's JSON metadata endpoint.
                if method=="GET":
                    p=safe_url(url)
                    if p.hostname!="archive.org" or not p.path.startswith("/metadata/"):raise ValueError("metadata-redirect")
                    data=response.read(MAX_BYTES+1)
                    if len(data)>MAX_BYTES:raise ValueError("metadata-too-large")
                    return status,response.headers,json.loads(data)
                return status,response.headers,None
        raise ValueError("redirect-limit")
def identity(row):
    return (row["source"],row["id"],row["url"],row.get("revision",""))
def probe(client,row):
    url=row["url"];p=safe_url(url)
    if p.hostname=="archive.org" and p.path.startswith("/download/"):
        parts=p.path.split("/",3)
        if len(parts)==4:
            identifier=urllib.parse.unquote(parts[2]);filename=urllib.parse.unquote(parts[3])
            meta="https://archive.org/metadata/"+urllib.parse.quote(identifier,safe="")+"/files"
            status,_,data=client.request(meta,"GET")
            if status==200:
                result=archive_file(data,filename)
                if result:return result,"verified"
            if status in (403,404,429,503):return None,"metadata-http-"+str(status)
    status,headers,_=client.request(url,"HEAD")
    length=head_length(headers,status)
    return ({"size":length,"md5":"","durationMs":0,"method":"audio-header"},"verified") if length else (None,"head-http-"+str(status))
def load(path):
    if not path.exists():return {"version":1,"observations":[],"attempts":[]}
    with gzip.open(path,"rt",encoding="utf-8") as stream:return json.load(stream)
def run(snapshot,output,per_source,seconds):
    with open(snapshot,encoding="utf-8") as stream:catalog=json.load(stream)["items"]
    previous=load(output)
    if previous.get("version")!=1:raise ValueError("unsupported-snapshot")
    observations={identity(x):x for x in previous.get("observations",[])}
    attempts={identity(x):x for x in previous.get("attempts",[])}
    now=int(time.time()*1000)
    client=Client(seconds,max(32,per_source*8))
    lock=threading.Lock();counts=collections.Counter()
    def save():
        with lock:
            data={"version":1,"observations":list(observations.values()),"attempts":list(attempts.values()),
                  "audit":{"requests":dict(client.requests),"currentBatch":dict(counts),"pausedHosts":sorted(client.paused)}}
            payload=gzip.compress(json.dumps(data,ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0)
            output.parent.mkdir(parents=True,exist_ok=True)
            temp=output.with_suffix(".tmp");temp.write_bytes(payload);temp.replace(output)
    def worker(source):
        candidates=[r for r in catalog if r.get("source")==source and r.get("url") and not r.get("size")]
        candidates.sort(key=lambda r:(-int(r.get("date") or 0),r["id"]))
        processed=0
        for row in candidates:
            if processed>=per_source or time.monotonic()>=client.deadline:break
            key=identity(row)
            with lock:
                if key in observations or now-attempts.get(key,{}).get("checkedAt",0)<7*86400000:continue
            try:
                result,status=probe(client,row)
            except RequestLimit:break
            except HostPaused:continue
            except (OSError,ValueError,urllib.error.URLError) as failure:
                result,status=None,"unavailable-"+type(failure).__name__
            checked=int(time.time()*1000)
            base={"source":key[0],"id":key[1],"url":key[2],"revision":key[3],"checkedAt":checked}
            with lock:
                attempts[key]=dict(base,status=status);counts[source+":"+status]+=1
                if result:observations[key]=dict(base,**result)
            processed+=1
            if processed%16==0:save()
        save()
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(worker,SOURCES))
    save()
    print("FILE_DETAILS",json.dumps({"verified":dict(collections.Counter(x["source"] for x in observations.values())),
          "attempts":dict(counts),"requests":dict(client.requests),"pausedHosts":sorted(client.paused)},sort_keys=True))
def self_test():
    assert head_length({"Content-Type":"audio/mpeg","Content-Length":"123"},200)==123
    assert head_length({"Content-Type":"text/html","Content-Length":"123"},200)==0
    assert head_length({"Content-Type":"audio/mpeg","Content-Length":"123","Content-Encoding":"gzip"},200)==0
    assert head_length({"Content-Type":"audio/mpeg","Content-Length":"123"},404)==0
    assert archive_file({"result":[{"name":"exact.mp3","size":"456","md5":"a"*32,"length":"1:03.5"}]},"exact.mp3")=={
        "size":456,"md5":"a"*32,"durationMs":63500,"method":"archive-file-metadata"}
    assert archive_file({"result":[{"name":"wrong.mp3","size":"456"}]},"exact.mp3") is None
    for url in ("http://archive.org/a","https://archive.org.evil.test/a","https://archive.org@evil.test/a","https://localhost/a"):
        try:safe_url(url)
        except ValueError:pass
        else:raise AssertionError(url)
    print("FILE_DETAILS_SELF_TEST PASS")
if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--snapshot",type=pathlib.Path,default=pathlib.Path("catalog-seed/verified-live.json"))
    parser.add_argument("--output",type=pathlib.Path,default=pathlib.Path("catalog-seed/file-details-20261203.json.gz"))
    parser.add_argument("--per-source",type=int,default=64)
    parser.add_argument("--seconds",type=int,default=180)
    parser.add_argument("--self-test",action="store_true")
    args=parser.parse_args()
    if args.self_test:self_test()
    else:
        if not 1<=args.per_source<=5000 or not 1<=args.seconds<=3600:parser.error("invalid budget")
        run(args.snapshot,args.output,args.per_source,args.seconds)
