#!/usr/bin/env python3
"""Fresh measurements of missing public audio fields, respecting provider denials.

No media persists outside a temporary directory. Old failures are not permanent.
A fresh pass retries every missing identity once; later passes respect cooldowns.
"""
import argparse
import collections
import concurrent.futures
import email.utils
import fractions
import gzip
import hashlib
import json
import pathlib
import queue
import re
import runpy
import subprocess
import tempfile
import threading
import time
import urllib.parse
import unittest

import requests
from bs4 import BeautifulSoup

REC=runpy.run_path("scripts/recover-file-inventory.py")
PROBE=runpy.run_path("scripts/enrich-catalog-file-info.py")
DRIVE_META=runpy.run_path("scripts/drive-metadata-pilot.py")
KEY=REC["key"]
POLICY=runpy.run_path("scripts/missing-fields-policy.py")
known_size=POLICY["known_size"]
known_duration=POLICY["known_duration"]
needs_media_fields=POLICY["needs_media_fields"]
archive=POLICY["archive"]
ROOT=pathlib.Path("catalog-seed")
MAX_FILE=512*1024*1024
MAX_HTML=512*1024
MAX_MS=86400000
FORMATS="mp3,mov,aac,flac,ogg,wav,asf,ape,matroska,amr,mp4,m4a,aiff,au,ac3,tta,wv"
DRIVE="drive"
FAMILIES=("drive","archive","nigun","shmil")
SMALL_SOURCES=("news","nigun","shmil")
SOURCE_ORDER=(*SMALL_SOURCES,"bot")
LOCAL=threading.local()

class Deferred(Exception):
    def __init__(self,reason,provider):
        super().__init__(reason)
        self.provider=provider
class Unavailable(Exception):
    def __init__(self,reason,provider=None):
        super().__init__(reason)
        self.provider=provider

def family(url):
    host=PROBE["safe_url"](url).hostname
    if host in ("drive.google.com","drive.usercontent.google.com","docs.google.com","googleusercontent.com") or host.endswith(".googleusercontent.com"):
        return DRIVE
    if host=="archive.org" or host.endswith(".archive.org"):return "archive"
    if host=="nigun.pages.dev":return "nigun"
    return "shmil"

def storage_provider(row,attempt):
    origin=family(row["url"])
    recorded=(attempt or {}).get("provider")
    return recorded if recorded in FAMILIES else origin

def retry_hours(status,failures=1):
    count=max(1,min(8,int(failures)))
    if "quota" in status or "429" in status or "rate-limit" in status:
        return min(24,6*2**(count-1))
    if "404" in status or "permission" in status or "403" in status or status in ("video-file","no-audio-stream","not-public-audio"):
        return min(168,24*2**(count-1))
    return min(24,2**(count-1))

def failure_series(status):
    if "quota" in status or "429" in status or "rate-limit" in status:return "quota"
    if status.startswith("http-5") or status in ("size-only","size-unverified","decode-timeout","ReadTimeout","ConnectionError"):return "transient"
    return status

def retry_at(attempt):
    if not attempt:return 0
    checked=int(attempt.get("checkedAt",0))
    return max(int(attempt.get("retryAt",0)),checked+retry_hours(attempt.get("status",""),attempt.get("failureCount",1))*3600000)

def status_due(attempt,now,fresh):
    # Even an explicit fresh pass must honor actual provider and file cooldown.
    return not attempt or now>=retry_at(attempt)

def published_metadata_only(row):
    # Nigun's own song cards publish the fields. Do not consume its media
    # endpoint budget or cause an origin-wide pause ahead of catalog refresh.
    return row.get("source")=="nigun"

def priority_sources(missing):
    """When downloading, order within providers without blocking independent providers."""
    remaining={row["source"] for row in missing}
    if PUBLIC_DRIVE_DOWNLOADS:return remaining.intersection(SOURCE_ORDER)
    small=remaining.intersection(SMALL_SOURCES)
    return small if small else remaining.intersection({"bot"})

def priority_rows(buckets):
    """Within an origin, finish smaller sources in fixed priority order."""
    for source in SOURCE_ORDER:
        yield from buckets.get(source,())

def provider_deadline(retry_after=None,hours=6):
    now=int(time.time()*1000)
    deadline=now+hours*3600000
    if retry_after:
        try:deadline=max(deadline,now+int(retry_after)*1000)
        except ValueError:
            try:deadline=max(deadline,int(email.utils.parsedate_to_datetime(retry_after).timestamp()*1000))
            except (ValueError,TypeError,OverflowError):pass
    return deadline

def quota_page(text):
    text=text.lower()
    return any(x in text for x in ("download quota", "download limit", "quota exceeded", "too many users have viewed or downloaded", "too many users have accessed", "rate limit exceeded"))

def confirm_url(raw,expected_id):
    soup=BeautifulSoup(raw,"html.parser")
    form=soup.select_one("form#download-form")
    if form is None or not expected_id:return None
    if str(form.get("method","get")).lower()!="get":return None
    pairs={}
    for i in form.select("input[name]"):
        k=i["name"]
        if k in pairs:return None
        pairs[k]=i.get("value","")
    if pairs.get("id")!=expected_id or not pairs.get("confirm"):return None
    # Only the public file's normal download confirmation, never another ID,
    # another endpoint inferred from a denial, an authenticated link or cookies.
    target=urllib.parse.urljoin("https://drive.usercontent.google.com/",form.get("action",""))
    p=PROBE["safe_url"](target)
    if p.hostname!="drive.usercontent.google.com" or p.path!="/download" or p.query or p.fragment:return None
    return target+"?"+urllib.parse.urlencode(pairs)

class Limiter:
    def __init__(self,end):
        self.end=end
        self.lock=threading.Lock()
        self.next_at={}
        self.paused={}
        self.retry_at={}
        self.failures=collections.Counter()
        self.quota=collections.Counter()
        self.requests=collections.Counter()
    def restore_failure_counts(self,counts):
        for provider,count in counts.items():
            if provider in FAMILIES:
                self.failures[provider]=max(0,int(count))

    def reserve(self,f):
        with self.lock:
            if f in self.paused:raise Deferred(self.paused[f],f)
            now=time.monotonic()
            slot=max(now,self.next_at.get(f,now))
            if slot>=self.end:raise Deferred("time-budget",f)
            self.next_at[f]=slot+(1.5 if f==DRIVE else 0.9)
            self.requests[f]+=1
        time.sleep(max(0,slot-time.monotonic()))
        with self.lock:
            if f in self.paused:raise Deferred(self.paused[f],f)
    def pause(self,f,reason,retry_after=None,status="http-429"):
        with self.lock:
            self.paused[f]=reason
            self.failures[f]+=1
            self.retry_at[f]=max(self.retry_at.get(f,0),provider_deadline(retry_after,retry_hours(status,self.failures[f])))
    def result(self,f,status):
        with self.lock:
            if status=="drive-download-quota":
                self.quota[f]+=1
                if self.quota[f]>=8:
                    self.paused[f]="consecutive-file-quota"
                    self.failures[f]+=1
                    self.retry_at[f]=max(self.retry_at.get(f,0),provider_deadline(hours=min(24,6*2**min(2,self.failures[f]-1))))
            elif status in ("verified","size-only"):
                self.quota[f]=0
                if f not in self.paused:self.failures[f]=0

def session():
    if not hasattr(LOCAL,"session"):
        LOCAL.session=requests.Session()
        LOCAL.session.headers.update({"User-Agent":"MusicUpdater-CatalogMetadata/1.0","Accept-Encoding":"identity"})
    return LOCAL.session

PUBLIC_DRIVE_DOWNLOADS = False

def deny_drive_media(row,url):
    """Drive metadata collection never requests the audio payload, even on redirects."""
    if family(url)!=DRIVE or PUBLIC_DRIVE_DOWNLOADS:return
    error=Unavailable("drive-metadata-only",DRIVE)
    ident=DRIVE_META["identity"]({**row,"url":url})
    if ident:
        fid,key=ident
        error.metadata_url="https://drive.google.com/file/d/"+fid+"/view"+("?resourcekey="+urllib.parse.quote(key,safe="") if key else "")
    raise error

def modified_header(row,url,raw):
    try:
        ident=DRIVE_META["identity"](row)
        if not ident or DRIVE_META["identity"]({**row,"url":url})!=ident:return 0
        dt=email.utils.parsedate_to_datetime(raw)
        if dt.tzinfo is None:return 0
        stamp=int(dt.timestamp()*1000)
        return stamp if 0<stamp<=time.time()*1000 else 0
    except (ValueError,TypeError,OverflowError,OSError):return 0

def download(row,path,limiter):
    url=row["url"]
    deadline=min(limiter.end,time.monotonic()+180)
    for _ in range(7):
        f=family(url)
        LOCAL.provider=f
        deny_drive_media(row,url)
        limiter.reserve(f)
        if time.monotonic()>=deadline:raise Unavailable("file-time-budget")
        with session().get(url,stream=True,allow_redirects=False,timeout=(10,25)) as res:
            status=res.status_code
            if status in (301,302,303,307,308):
                if not res.headers.get("Location"):raise Unavailable("missing-redirect")
                url=urllib.parse.urljoin(url,res.headers["Location"])
                PROBE["safe_url"](url)
                if res.headers.get("Retry-After"):
                    delay=Unavailable("redirect-retry-after",family(url))
                    delay.retry_at=provider_deadline(res.headers["Retry-After"],0)
                    raise delay
                continue
            if status==429 or (status>=400 and res.headers.get("Retry-After")):
                limiter.pause(f,"provider-rate-limit" if status==429 else "provider-retry-after",res.headers.get("Retry-After"),"http-"+str(status))
                raise Unavailable("http-"+str(status),f)
            if status==403:
                data=res.raw.read(MAX_HTML+1,decode_content=True)
                msg=data.decode("utf-8","replace")
                if f==DRIVE and quota_page(msg):raise Unavailable("drive-download-quota",f)
                if "rate limit" in msg.lower() or res.headers.get("Retry-After"):limiter.pause(f,"provider-rate-limit",res.headers.get("Retry-After"))
                raise Unavailable("http-403-permission")
            if status!=200:raise Unavailable("http-"+str(status),f)
            mime=res.headers.get("Content-Type","").split(";",1)[0].lower().strip()
            if mime.startswith("text/") or mime in ("application/json","application/xhtml+xml"):
                data=res.raw.read(MAX_HTML+1,decode_content=True)
                if len(data)>MAX_HTML:raise Unavailable("html-too-large")
                msg=data.decode("utf-8","replace")
                if f==DRIVE:
                    if quota_page(msg):raise Unavailable("drive-download-quota",f)
                    target=confirm_url(msg,row.get("driveId",""))
                    if target:
                        url=target
                        continue
                raise Unavailable("not-public-audio")
            if not (mime.startswith("audio/") or mime in ("application/octet-stream","application/ogg","application/x-flac","video/mp4")):
                raise Unavailable("not-audio-content-type")
            declared=res.headers.get("Content-Length")
            if declared and (not declared.isdigit() or not 0<int(declared)<=MAX_FILE):raise Unavailable("file-size-limit")
            if res.headers.get("Content-Encoding","").lower() not in ("","identity"):raise Unavailable("encoded-response")
            length=0
            digest=hashlib.md5(usedforsecurity=False)
            with path.open("wb") as out:
                for block in res.iter_content(262144):
                    if time.monotonic()>=deadline:raise Unavailable("file-time-budget")
                    length+=len(block)
                    if length>MAX_FILE:raise Unavailable("file-size-limit")
                    out.write(block)
                    digest.update(block)
            if length<=0 or (declared and length!=int(declared)):raise Unavailable("incomplete-file")
            return length,digest.hexdigest(),modified_header(row,url,res.headers.get("Last-Modified",""))
    raise Unavailable("redirect-limit")

def archive_listing_size(row, limiter):
    parsed = PROBE["safe_url"](row["url"])
    parts = parsed.path.split("/", 3)
    if (parsed.hostname != "archive.org" or parsed.query or len(parts) != 4
            or parts[1] != "download" or not re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]*", parts[2])):
        return None
    filename = urllib.parse.unquote(parts[3])
    url = "https://archive.org/metadata/" + parts[2] + "/files"
    LOCAL.provider = "archive"
    limiter.reserve("archive")
    with session().get(url, stream=True, allow_redirects=False, timeout=(10,15)) as response:
        status = response.status_code
        wait = response.headers.get("Retry-After")
        if wait or status == 429:
            limiter.pause("archive", "provider-retry-after", wait, "http-" + str(status))
            raise Unavailable("http-" + str(status), "archive")
        if status != 200:
            raise Unavailable("http-" + str(status), "archive")
        if response.headers.get("Content-Type","").split(";")[0].strip().lower() != "application/json":
            return None
        data = bytearray()
        for chunk in response.iter_content(65536):
            data.extend(chunk)
            if len(data) > MAX_HTML:
                return None
        listing = json.loads(data)
        entries = listing.get("result") if isinstance(listing, dict) else None
        if not isinstance(entries, list) or sum(isinstance(e,dict) and e.get("name")==filename for e in entries) != 1:
            return None
        found = PROBE["archive_file"](listing, filename)
        if found and found["size"] <= 64*1024**3:
            return {"size":found["size"], "md5":found["md5"], "method":"archive-file-metadata"}
        return None

def probe_exact_size(row,limiter):
    """Independent exact byte count via an identity-encoded audio HEAD response.

    Never interpret HTML, a partial range, compressed transfer size, or an
    opaque response as a verified audio length. The same limiter and retry
    rules used for full downloads apply.
    """
    url=row["url"]
    for _ in range(7):
        f=family(url)
        LOCAL.provider=f
        deny_drive_media(row,url)
        limiter.reserve(f)
        with session().head(url,allow_redirects=False,timeout=(10,15)) as res:
            status=res.status_code
            if status==429 or (status>=400 and res.headers.get("Retry-After")):
                limiter.pause(f,"provider-rate-limit" if status==429 else "provider-retry-after",res.headers.get("Retry-After"),"http-"+str(status))
                raise Unavailable("http-"+str(status),f)
            if status in (301,302,303,307,308):
                location=res.headers.get("Location")
                if not location:return None
                url=urllib.parse.urljoin(url,location)
                PROBE["safe_url"](url)
                if res.headers.get("Retry-After"):
                    delay=Unavailable("redirect-retry-after",family(url))
                    delay.retry_at=provider_deadline(res.headers["Retry-After"],0)
                    raise delay
                continue
            mime=res.headers.get("Content-Type","").split(";",1)[0].strip().lower()
            if not (mime.startswith("audio/") or mime in ("application/ogg","application/x-flac")):return None
            size=PROBE["head_length"](res.headers,status)
            if 0<size<=64*1024**3:
                return {"size":size,"md5":"","method":"audio-header"}
            return None
    return None

def no_audio_error(stderr):
    # ffmpeg probes attached cover art even with -vn. Ignore only its known
    # invalid-PNG message, never a warning about audio frames or the container.
    return all(re.fullmatch(rb"\[png @ 0x[0-9a-fA-F]+\] Invalid PNG signature 0x[0-9A-Fa-f]+\.",line)
               for line in stderr.splitlines())

def audio_measure(path,size,md5):
    common=["-v","error","-protocol_whitelist","file,pipe","-format_whitelist",FORMATS]
    cmd=["ffprobe",*common,"-show_entries","stream=codec_type,codec_name,sample_rate,channels:stream_disposition=attached_pic","-of","json",str(path)]
    try:
        info=subprocess.run(cmd,capture_output=True,check=True,timeout=40)
        streams=json.loads(info.stdout)["streams"]
    except (subprocess.SubprocessError,OSError,ValueError,KeyError):
        # The complete transfer proved the byte count. Preserve it independently
        # when an audio stream header also proves the payload is audio.
        with path.open("rb") as stream:
            encoding=PROBE["audio_encoding"](stream.read(128*1024))
        if encoding:
            return {"size":size,"md5":md5,"method":"full-file-bytes",**encoding}
        raise
    audio=next((x for x in streams if x.get("codec_type")=="audio"),None)
    if audio is None:raise Unavailable("no-audio-stream")
    if any(s.get("codec_type")=="video" and not s.get("disposition",{}).get("attached_pic") for s in streams):
        raise Unavailable("video-file")
    result={"size":size,"md5":md5,"method":"full-file-bytes"}
    pcm=path.with_suffix(".pcm")
    try:
        # Count actual decoded playback samples instead of extrapolating bitrate.
        command=["ffmpeg","-nostdin",*common,"-xerror","-i",str(path),"-map","0:a:0","-vn","-sn","-dn",
                 "-ac","1","-ar","8000","-t","86401","-f","s16le","-y",str(pcm)]
        try:p=subprocess.run(command,capture_output=True,timeout=180)
        except (subprocess.SubprocessError,OSError):p=None
        if p is not None and p.returncode==0 and no_audio_error(p.stderr) and pcm.exists():
            count=pcm.stat().st_size
            ms=round(count/16)
            if count%2==0 and 0<ms<=MAX_MS:
                result.update(durationMs=ms,method="full-decoded-audio")
        if not result.get("durationMs"):
            # Alternate exact method: decoded frame sample counts, with no bitrate estimate.
            try:
                frame_run=subprocess.run(["ffprobe",*common,"-select_streams","a:0","-show_frames","-show_entries","frame=nb_samples,sample_rate:stream=sample_rate","-of","json",str(path)],capture_output=True,timeout=180)
                if frame_run.returncode==0 and no_audio_error(frame_run.stderr):
                    frame_data=json.loads(frame_run.stdout)
                    rate=int(audio.get("sample_rate",0))
                    duration=frame_duration(frame_data.get("frames",[]),rate)
                    if duration:result.update(durationMs=duration,method="full-decoded-audio")
            except (subprocess.SubprocessError,OSError,ValueError,KeyError):pass
        return result
    finally:
        pcm.unlink(missing_ok=True)

def frame_duration(frames,default_rate):
    if not frames:return 0
    total=fractions.Fraction(0)
    try:
        for frame in frames:
            samples=int(frame.get("nb_samples",0));rate=int(frame.get("sample_rate") or default_rate)
            if not 0<samples<=10000000 or not 0<rate<=768000:return 0
            total+=fractions.Fraction(samples,rate)
            if total>86400:return 0
        ms=round(total*1000)
        return ms if 0<ms<=MAX_MS else 0
    except (ValueError,TypeError,ZeroDivisionError):return 0

def measure(row,limiter):
    with tempfile.TemporaryDirectory() as td:
        path=pathlib.Path(td)/"audio.bin"
        size,md5,modified=download(row,path,limiter)
        if (row.get("size") and size!=row["size"]) or (row.get("md5") and row["md5"].lower()!=md5):
            raise Unavailable("different-file-identity")
        result=audio_measure(path,size,md5)
        if modified and result.get("method")=="full-decoded-audio":
            result["verifiedDriveModified"]=modified
        return result

def write(path,data):
    tmp=path.with_suffix(".incoming")
    tmp.write_bytes(gzip.compress(json.dumps(data,ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0))
    tmp.replace(path)

def run(args):
    catalog=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))["items"]
    rows={KEY(r):r for r in catalog if r.get("source") in REC["SOURCES"] and r.get("id") and r.get("url")}
    target=ROOT/REC["NAME"]
    prior=REC["load_gzip"](target.read_bytes())
    old={KEY(r):r for r in prior["observations"]}
    past={KEY(r):r for r in prior["attempts"]}
    observations=[];attempts=[]
    counts=collections.defaultdict(collections.Counter)
    limiter=Limiter(time.monotonic()+args.seconds)
    lock=threading.Lock()
    queues={f:queue.Queue() for f in FAMILIES}
    now=int(time.time()*1000)
    # Persist origin-wide cooldowns across runs, including the original report format.
    report_path=pathlib.Path("fresh-scan-report.json")
    previous_report=json.loads(report_path.read_text(encoding="utf-8")) if report_path.exists() else {}
    limiter.restore_failure_counts(previous_report.get("provider_failure_counts",{}))
    for f,reason in previous_report.get("paused_families",{}).items():
        if f not in FAMILIES:continue
        deadline=int(previous_report.get("retry_at_ms",{}).get(f,0))
        if not deadline:
            latest=0
            for k,attempt in past.items():
                if k not in rows:continue
                try:origin=storage_provider(rows[k],attempt)
                except ValueError:continue
                if origin==f:latest=max(latest,int(attempt.get("checkedAt",0)))
            deadline=latest+6*3600000
        if not limiter.failures[f]:limiter.failures[f]=1
        if now<deadline:limiter.paused[f]=reason;limiter.retry_at[f]=deadline
    buckets={f:collections.defaultdict(list) for f in FAMILIES}
    origin_counts=collections.defaultdict(collections.Counter)
    missing=sorted((r for r in rows.values() if needs_media_fields(r,old.get(KEY(r),{}))),
                   key=lambda r:(known_size(r,old.get(KEY(r),{})),past.get(KEY(r),{}).get("checkedAt",0),-int(r.get("date") or 0),r["id"]))
    active=priority_sources([r for r in missing if not published_metadata_only(r)])
    for row in missing:
        source=row["source"]
        counts[source]["missing_at_start"]+=1
        try:f=storage_provider(row,past.get(KEY(row)))
        except ValueError:counts[source]["unsupported_origin"]+=1;continue
        origin_counts[source][f]+=1
        if published_metadata_only(row):
            counts[source]["published_metadata_pending"]+=1;continue
        if source not in active:
            counts[source]["priority_deferred"]+=1;continue
        if f==DRIVE and not PUBLIC_DRIVE_DOWNLOADS:
            counts[source]["metadata_only_pending"]+=1;continue
        if not status_due(past.get(KEY(row)),now,args.fresh):
            counts[source]["cooldown"]+=1;continue
        if f in limiter.paused:
            counts[source]["provider_cooldown"]+=1;continue
        buckets[f][source].append(row)
        counts[source]["eligible"]+=1
    for f in FAMILIES:
        for row in priority_rows(buckets[f]):queues[f].put(row)

    def checkpoint(final=False):
        next_eligible={}
        next_active=active
        write(pathlib.Path("fresh-observations.gz"),{"version":1,"observations":observations,"attempts":attempts})
        if final:
            known=list(rows.values())+prior["observations"]+prior.get("attempts",[])
            merged=REC["merge"](known,[prior,{"version":1,"observations":observations,"attempts":attempts}])
            after={KEY(r):r for r in merged["observations"]}
            for k,r in rows.items():
                c=counts[r["source"]];prev=old.get(k,{});new=after.get(k,{})
                c["before_size"]+=int(known_size(r,prev))
                c["after_size"]+=int(known_size(r,new))
                c["before_durationMs"]+=int(POLICY["actual_duration"](r,prev))
                c["after_durationMs"]+=int(POLICY["actual_duration"](r,new))
                c["exact_size"]+=int(bool(new.get("size") or r.get("size")))
                c["published_size_only"]+=int(not(new.get("size") or r.get("size")) and bool(r.get("sizeEstimate")))
                c["duration_not_applicable"]+=int(archive(r))
                c["after_both"]+=int(not needs_media_fields(r,new))
                c["missing_size"]+=int(not known_size(r,new))
                c["missing_durationMs"]+=int(not known_duration(r,new))
                c["missing_either"]+=int(needs_media_fields(r,new))
                c["new_size"]+=int(not known_size(r,prev) and known_size(r,new))
                c["new_durationMs"]+=int(not POLICY["actual_duration"](r,prev) and POLICY["actual_duration"](r,new))
                c["rows"]+=1
            next_active=priority_sources([r for k,r in rows.items() if not published_metadata_only(r) and needs_media_fields(r,after.get(k,{}))])
            merged_attempts={KEY(r):r for r in merged["attempts"]}
            origin_counts.clear()
            for k,r in rows.items():
                v=after.get(k,{})
                if not needs_media_fields(r,v):continue
                try:f=storage_provider(r,merged_attempts.get(k))
                except ValueError:continue
                origin_counts[r["source"]][f]+=1
                at=max(retry_at(merged_attempts.get(k)),limiter.retry_at.get(f,0),int(time.time()*1000))
                if (PUBLIC_DRIVE_DOWNLOADS or f!=DRIVE) and not published_metadata_only(r) and r["source"] in next_active and (f not in next_eligible or at<next_eligible[f]):next_eligible[f]=at
            write(target,merged)
        report={"fresh_pass":args.fresh,"started_at_ms":now,"by_source":counts,
                "priority_policy":"ordered-within-provider" if PUBLIC_DRIVE_DOWNLOADS else "small-sources-first",
                "published_metadata_only_sources":["nigun"],
                "drive_policy":"public-temporary-download" if PUBLIC_DRIVE_DOWNLOADS else "metadata-only-no-media-transfer",
                "active_sources":[s for s in SOURCE_ORDER if s in active],
                "next_active_sources":[s for s in SOURCE_ORDER if s in next_active],
                "requests":dict(limiter.requests),"paused_families":dict(limiter.paused),"retry_at_ms":dict(limiter.retry_at),"provider_failure_counts":dict(limiter.failures),
                "missing_by_source_and_provider":origin_counts,"next_eligible_at_ms":next_eligible,
                "unattempted":{f:q.qsize() for f,q in queues.items()}}
        pathlib.Path("fresh-scan-report.json").write_text(json.dumps(report,sort_keys=True,indent=2),encoding="utf-8")
        print("FRESH_SCAN",json.dumps(report,sort_keys=True),flush=True)

    def worker(f):
        while time.monotonic()<limiter.end:
            if f in limiter.paused:break
            try:row=queues[f].get_nowait()
            except queue.Empty:break
            result=None
            stop_worker=False
            metadata_url=""
            blocked_until=0
            LOCAL.provider=f
            actual_provider=f
            try:
                previous_observation=old.get(KEY(row),{})
                if not known_size(row,previous_observation):
                    result=(archive_listing_size(row,limiter) if archive(row) and family(row["url"])=="archive"
                            else probe_exact_size(row,limiter))
                if not archive(row) and (not known_duration(row,previous_observation) or not (known_size(row,previous_observation) or result)):
                    # Keep a verified HEAD size even if the full download or
                    # decoding subsequently raises an exception.
                    result=measure(row,limiter)
                actual_provider=LOCAL.provider
                combined={**previous_observation,**(result or {})}
                if not needs_media_fields(row,combined):
                    status="verified"
                else:
                    status="size-only" if result else "size-unverified"
            except Deferred as e:
                if e.provider==f or str(e)=="time-budget":
                    if result is None:
                        queues[f].put(row)
                        break
                    stop_worker=True
                # A redirected identity points at another provider in cooldown.
                # Defer just that identity, not unrelated files in this worker.
                actual_provider=e.provider
                blocked_until=limiter.retry_at.get(e.provider,0)
                status="provider-deferred"
            except Unavailable as e:
                status=str(e)[:100]
                actual_provider=e.provider or LOCAL.provider
                blocked_until=getattr(e,"retry_at",0)
                metadata_url=getattr(e,"metadata_url","")
            except (requests.RequestException,subprocess.SubprocessError,OSError,ValueError,KeyError) as e:
                actual_provider=LOCAL.provider
                status=type(e).__name__
            checked=int(time.time()*1000)
            k=KEY(row);base=dict(zip(("source","id","url","revision"),k),checkedAt=checked)
            limiter.result(actual_provider,status)
            previous=past.get(k,{})
            failures=0 if status=="verified" else 1+int(previous.get("failureCount",0)) if previous.get("provider",actual_provider)==actual_provider and failure_series(previous.get("status",""))==failure_series(status) else 1
            defer_at=max(blocked_until,limiter.retry_at.get(actual_provider,0),checked+retry_hours(status,failures)*3600000) if status!="verified" else 0
            with lock:
                counts[row["source"]]["attempted"]+=1
                counts[row["source"]]["status_"+status]+=1
                attempt=dict(base,status=status,failureCount=failures,retryAt=defer_at,provider=actual_provider)
                if metadata_url:attempt["driveMetadataUrl"]=metadata_url
                attempts.append(attempt)
                if result:
                    size_method="full-file-bytes" if result["method"] in ("full-file-bytes","full-decoded-audio") else result["method"]
                    fields={"size":[result["size"],size_method,checked]}
                    if result.get("durationMs"):
                        fields["durationMs"]=[result["durationMs"],"full-decoded-audio",checked]
                    observations.append(dict(base,**result,fieldEvidence=fields))
                if len(attempts)%25==0:checkpoint()
            if stop_worker:break
    try:
        # One worker per origin family: no multi-runner quota amplification.
        with concurrent.futures.ThreadPoolExecutor(max_workers=len(FAMILIES)) as pool:
            for future in [pool.submit(worker,f) for f in FAMILIES]:future.result()
    finally:
        with lock:checkpoint(final=True)

class Tests(unittest.TestCase):
    def test_modified_identity(self):
        url="https://drive.usercontent.google.com/download?id=abcdefghij"
        row={"url":url}
        raw="Wed, 03 Dec 2025 12:00:00 GMT"
        self.assertEqual(modified_header(row,url,raw),1764763200000)
        self.assertFalse(modified_header(row,url+"z",raw))
        self.assertFalse(modified_header(row,url,"bad"))
        self.assertFalse(modified_header(row,url,raw.replace("2025","2099")))
    def test_published_size_satisfies_catalog(self):
        self.assertTrue(known_size({"sizeEstimate":123},{}))
        self.assertFalse(needs_media_fields({"sizeEstimate":123,"durationMs":4000},{}))
        self.assertFalse(needs_media_fields({"sizeEstimate":123,"fileName":"album.7z"},{}))
        self.assertTrue(needs_media_fields({"sizeEstimate":123},{}))
    def test_quota_temporarily_deferred(self):
        row={"status":"drive-download-quota","checkedAt":1000}
        self.assertFalse(status_due(row,1001,True))
        self.assertFalse(status_due(row,1000+5*3600000,False))
        self.assertTrue(status_due(row,1000+6*3600000,False))
        self.assertTrue(quota_page("Too many users have viewed or downloaded this file recently."))
        self.assertFalse(quota_page("Google Drive cannot scan this file for viruses"))
    def test_retry_backoff_and_explicit_cooldown(self):
        self.assertEqual([retry_hours("drive-download-quota",n) for n in (1,2,3,4)],[6,12,24,24])
        self.assertEqual([retry_hours("http-502",n) for n in (1,2,3,4,5,6)],[1,2,4,8,16,24])
        self.assertFalse(status_due({"status":"provider-deferred","checkedAt":1000,"retryAt":200000000},10000000,True))
    def test_provider_backoff_survives_restarts(self):
        from unittest.mock import patch
        saved={}
        for hours in (1,2,4,8,16,24,24):
            limiter=Limiter(time.monotonic()+60)
            limiter.restore_failure_counts(saved)
            with patch("time.time",return_value=1000):
                limiter.pause("nigun","provider-retry-after","60","http-502")
            self.assertEqual(limiter.retry_at["nigun"],1000000+hours*3600000)
            saved=dict(limiter.failures)

    def test_redirect_provider_next_pass(self):
        row={"url":"https://nigun.pages.dev/d/example"}
        self.assertEqual(storage_provider(row,{"provider":"drive"}),"drive")
        self.assertEqual(storage_provider(row,{}),"nigun")
        self.assertEqual(storage_provider(row,{"provider":"invalid"}),"nigun")

    def test_redirect_to_drive_is_stopped_before_media_request(self):
        from unittest.mock import MagicMock, patch
        origin="https://nigun.pages.dev/d/example"
        target="https://drive.usercontent.google.com/download?id=example"
        responses=[]
        for status,headers in [(302,{"Location":target}),(502,{"Retry-After":"172800"})]:
            response=MagicMock()
            response.__enter__.return_value=response
            response.status_code=status
            response.headers=headers
            responses.append(response)
        limiter=Limiter(time.monotonic()+60)
        start=int(time.time()*1000)
        with patch(__name__+".session") as client:
            client.return_value.get.side_effect=responses
            with self.assertRaises(Unavailable) as failed:
                download({"url":origin},pathlib.Path("unused"),limiter)
        self.assertEqual(failed.exception.provider,DRIVE)
        self.assertEqual(str(failed.exception),"drive-metadata-only")
        self.assertNotIn(DRIVE,limiter.retry_at)
        self.assertNotIn("nigun",limiter.paused)
        self.assertEqual(client.return_value.get.call_count,1)

    def test_confirmation_exact_id(self):
        html='<form id="download-form" action="https://drive.usercontent.google.com/download" method="get"><input name="id" value="abc"><input name="confirm" value="t"></form>'
        self.assertEqual(confirm_url(html,"abc"),"https://drive.usercontent.google.com/download?id=abc&confirm=t")
        self.assertIsNone(confirm_url(html,"def"))
        self.assertIsNone(confirm_url(html.replace('method="get"','method="post"'),"abc"))
    def test_pause_after_consecutive_quota(self):
        l=Limiter(time.monotonic()+20)
        for _ in range(7):l.result(DRIVE,"drive-download-quota")
        self.assertNotIn(DRIVE,l.paused)
        l.result(DRIVE,"verified")
        for _ in range(8):l.result(DRIVE,"drive-download-quota")
        self.assertIn(DRIVE,l.paused)
    def test_nigun_uses_published_metadata_not_media_worker(self):
        self.assertTrue(published_metadata_only({"source":"nigun"}))
        self.assertFalse(published_metadata_only({"source":"news"}))
        remaining=[{"source":"nigun"},{"source":"bot"}]
        self.assertEqual(priority_sources([r for r in remaining if not published_metadata_only(r)]),{"bot"})
    def test_audio_errors_still_rejected(self):
        msg=b"[png @ 0x1ab] Invalid PNG signature 0xFFD8."
        self.assertTrue(no_audio_error(msg))
        self.assertFalse(no_audio_error(msg+b"\n[mp3] corrupt frame"))
    def test_enabled_media_sources(self):
        global PUBLIC_DRIVE_DOWNLOADS
        old=PUBLIC_DRIVE_DOWNLOADS
        try:
            PUBLIC_DRIVE_DOWNLOADS=True
            self.assertTrue(published_metadata_only({"source":"nigun"}))
            self.assertEqual(priority_sources([{"source":"news"},{"source":"bot"}]),{"news","bot"})
        finally:PUBLIC_DRIVE_DOWNLOADS=old
    def test_strict_source_priority(self):
        missing=[{"source":"bot"},{"source":"news"},{"source":"shmil"},{"source":"nigun"}]
        self.assertEqual(priority_sources(missing),{"news","nigun","shmil"})
        self.assertEqual(priority_sources([missing[0],missing[2]]),{"shmil"})
        self.assertEqual(priority_sources([missing[0]]),{"bot"})
        self.assertEqual(priority_sources([]),set())
        self.assertEqual(list(priority_rows({"bot":[1,2,3],"news":[4],"shmil":[5,6],"nigun":[7]})),[4,7,5,6,1,2,3])

    def test_drive_media_is_never_requested(self):
        from unittest.mock import patch
        row={"url":"https://drive.google.com/file/d/abcdef123456/view"}
        with patch(__name__+".session") as client:
            for action in (lambda:download(row,pathlib.Path("unused"),Limiter(time.monotonic()+60)),
                           lambda:probe_exact_size(row,Limiter(time.monotonic()+60))):
                with self.assertRaises(Unavailable) as error:action()
                self.assertEqual(str(error.exception),"drive-metadata-only")
                self.assertEqual(error.exception.metadata_url,row["url"])
            client.assert_not_called()

    def test_archive_size_from_exact_listing_entry(self):
        from unittest.mock import MagicMock, patch
        row = {"url":"https://archive.org/download/fixture/a%20b.zip"}
        entry = {"name":"a b.zip","size":"1234","length":"30"}
        with patch(__name__+".session") as client:
            response = client.return_value.get.return_value.__enter__.return_value
            response.status_code = 200
            response.headers = {"Content-Type":"application/json"}
            limiter = MagicMock()
            for entries, expected in (([entry],1234), ([entry,entry],0), ([dict(entry,name="other.zip")],0)):
                response.iter_content.return_value = [json.dumps({"result":entries}).encode()]
                result = archive_listing_size(row,limiter) or {}
                self.assertEqual(result.get("size",0),expected)
                self.assertNotIn("durationMs",result)
            self.assertEqual(client.return_value.get.call_args.args[0],"https://archive.org/metadata/fixture/files")
            response.status_code = 503
            response.headers = {"Retry-After":"86400"}
            with self.assertRaises(Unavailable):
                archive_listing_size(row,limiter)
            limiter.pause.assert_called_once_with("archive","provider-retry-after","86400","http-503")

    def test_independent_size_probe(self):
        from unittest.mock import MagicMock, patch
        response=MagicMock()
        response.__enter__.return_value=response
        response.status_code=200
        row={"url":"https://nigun.pages.dev/d/fixture"}
        with patch(__name__+".session") as client:
            client.return_value.head.return_value=response
            response.headers={"Content-Type":"audio/mpeg","Content-Length":"12345"}
            self.assertEqual(probe_exact_size(row,Limiter(time.monotonic()+60)),{"size":12345,"md5":"","method":"audio-header"})
            for headers in (
                {"Content-Type":"text/html","Content-Length":"12345"},
                {"Content-Type":"application/octet-stream","Content-Length":"12345"},
                {"Content-Type":"audio/mpeg","Content-Length":"12345","Content-Encoding":"gzip"}):
                response.headers=headers
                self.assertIsNone(probe_exact_size(row,Limiter(time.monotonic()+60)))
            response.headers={"Content-Type":"audio/mpeg","Content-Length":"12345"}
            response.status_code=206
            self.assertIsNone(probe_exact_size(row,Limiter(time.monotonic()+60)))
    def test_frame_duration(self):
        self.assertEqual(frame_duration([{"nb_samples":24000},{"nb_samples":24000}],48000),1000)
        self.assertEqual(frame_duration([{"nb_samples":24000},{"nb_samples":0}],48000),0)
    def test_retry_after_not_shortened(self):
        self.assertGreaterEqual(provider_deadline("28800"),int(time.time()*1000)+28799000)
    def test_decode_fixture(self):
        with tempfile.TemporaryDirectory() as td:
            path=pathlib.Path(td)/"fixture.wav"
            subprocess.run(["ffmpeg","-v","error","-f","lavfi","-i","sine=frequency=440:duration=2.5","-y",str(path)],check=True)
            data=audio_measure(path,path.stat().st_size,"")
            self.assertEqual(data["durationMs"],2500)
            self.assertEqual(data["size"],path.stat().st_size)
            from unittest.mock import patch
            with patch("subprocess.run",side_effect=subprocess.CalledProcessError(1,["ffprobe"])):
                retained=audio_measure(path,path.stat().st_size,"")
            self.assertEqual(retained["size"],path.stat().st_size)
            self.assertNotIn("durationMs",retained)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--fresh",action="store_true")
    p.add_argument("--seconds",type=int,default=12600)
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--public-drive-downloads", action="store_true")
    a=p.parse_args()
    PUBLIC_DRIVE_DOWNLOADS = a.public_drive_downloads
    if a.self_test:unittest.main(argv=["fresh-inventory"])
    else:run(a)
