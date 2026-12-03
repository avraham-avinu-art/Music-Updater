#!/usr/bin/env python3
"""Build-host only. Public metadata, HEAD and strictly bounded audio-header ranges.
Never download whole audio files; honor provider denials and rate limits."""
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
RANGE_BYTES = 128 * 1024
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
def audio_duration(data):
    """Duration proven by a media header or total frame/sample count."""
    if len(data)>=12 and data[:4]==b"RIFF" and data[8:12]==b"WAVE":
        pos=12;rate=0
        while pos+8<=len(data):
            tag=data[pos:pos+4];length=int.from_bytes(data[pos+4:pos+8],"little")
            if tag==b"fmt " and pos+24<=len(data):
                kind=int.from_bytes(data[pos+8:pos+10],"little")
                if kind in (1,3,65534):rate=int.from_bytes(data[pos+16:pos+20],"little")
            if tag==b"data" and rate>0:return round(length*1000/rate)
            pos+=8+length+(length&1)
    if data[:4]==b"fLaC" and len(data)>=42 and (data[4]&127)==0 and int.from_bytes(data[5:8],"big")==34:
        bits=int.from_bytes(data[18:26],"big")
        rate=bits>>44;samples=bits&((1<<36)-1)
        if rate and samples:return round(samples*1000/rate)
    # A complete MP4 movie header can establish time without decoding audio.
    if len(data)>=12 and data[4:8]==b"ftyp":
        pos=0
        while True:
            pos=data.find(b"mvhd",pos)
            if pos<0:break
            if pos>=4 and pos+24<=len(data):
                atom=int.from_bytes(data[pos-4:pos],"big");version=data[pos+4]
                off=pos+(24 if version==1 else 16);width=8 if version==1 else 4
                if version in (0,1) and atom>=off-pos+8+width and off+4+width<=len(data):
                    scale=int.from_bytes(data[off:off+4],"big")
                    ticks=int.from_bytes(data[off+4:off+4+width],"big")
                    if scale and ticks and ticks!=(1<<(8*width))-1:
                        ms=round(ticks*1000/scale)
                        if 0<ms<=86400000:return ms
            pos+=4
    # MPEG Layer III: exact Xing/Info or VBRI frame count; never guess CBR.
    start=0
    if len(data)>=10 and data[:3]==b"ID3":
        if any(v&128 for v in data[6:10]):return 0
        start=10+sum(v<<(7*(3-i)) for i,v in enumerate(data[6:10]))
        if data[5]&16:start+=10
    for i in range(start,min(len(data)-40,start+8192)):
        h=int.from_bytes(data[i:i+4],"big")
        if h&0xffe00000!=0xffe00000:continue
        version=(h>>19)&3;layer=(h>>17)&3;rate_index=(h>>10)&3
        if version==1 or layer!=1 or rate_index==3 or ((h>>12)&15) in (0,15):continue
        rate=(44100,48000,32000)[rate_index]//(1 if version==3 else 2 if version==2 else 4)
        samples=1152 if version==3 else 576
        mono=((h>>6)&3)==3
        side=(17 if mono else 32) if version==3 else (9 if mono else 17)
        offset=i+4+(0 if h&0x10000 else 2)+side
        if offset+12<=len(data) and data[offset:offset+4] in (b"Xing",b"Info") and int.from_bytes(data[offset+4:offset+8],"big")&1:
            frames=int.from_bytes(data[offset+8:offset+12],"big")
            ms=round(frames*samples*1000/rate)
            if 0<ms<=86400000:return ms
        offset=i+36
        if offset+18<=len(data) and data[offset:offset+4]==b"VBRI":
            frames=int.from_bytes(data[offset+14:offset+18],"big")
            ms=round(frames*samples*1000/rate)
            if 0<ms<=86400000:return ms
        break
    return 0

def audio_encoding(data):
    """Describe encoding only after verifying a stream header or two MP3 frames."""
    if data.startswith(b"fLaC") and len(data)>=42 and data[4]&127==0 and int.from_bytes(data[5:8],"big")==34:
        packed=int.from_bytes(data[18:26],"big")
        rate=packed>>44
        if 0<rate<=655350:
            return {"codec":"FLAC","sampleRateHz":rate,"channels":1+((packed>>41)&7)}
    if data[:4]==b"RIFF" and data[8:12]==b"WAVE":
        pos=12
        while pos+8<=len(data):
            length=int.from_bytes(data[pos+4:pos+8],"little")
            if data[pos:pos+4]==b"fmt " and length>=16 and pos+24<=len(data):
                kind=int.from_bytes(data[pos+8:pos+10],"little")
                channels=int.from_bytes(data[pos+10:pos+12],"little")
                rate=int.from_bytes(data[pos+12:pos+16],"little")
                if kind in (1,3) and 0<channels<=32 and 0<rate<=768000:
                    return {"codec":"PCM" if kind==1 else "IEEE float","sampleRateHz":rate,"channels":channels}
            pos+=8+length+(length&1)
    pos=0
    if data.startswith(b"ID3"):
        if len(data)<10 or any(v&128 for v in data[6:10]):return {}
        pos=10+sum(v<<(7*(3-i)) for i,v in enumerate(data[6:10]))
        if data[3]==4 and data[5]&16:pos+=10
    for start in range(pos,min(len(data)-4,pos+8192)):
        header=int.from_bytes(data[start:start+4],"big")
        if header&0xffe00000!=0xffe00000:continue
        version=(header>>19)&3;layer=(header>>17)&3;idx=(header>>12)&15;freq=(header>>10)&3
        if version==1 or layer!=1 or idx in (0,15) or freq==3:continue
        rates=(0,32,40,48,56,64,80,96,112,128,160,192,224,256,320) if version==3 else (0,8,16,24,32,40,48,56,64,80,96,112,128,144,160)
        rate=(44100,48000,32000)[freq]//(1 if version==3 else 2 if version==2 else 4)
        end=start+(144000 if version==3 else 72000)*rates[idx]//rate+((header>>9)&1)
        if end+4>len(data):continue
        second=int.from_bytes(data[end:end+4],"big")
        if (header^second)&0xfffe0c00 or (second>>12)&15 in (0,15):continue
        result={"codec":"MP3","sampleRateHz":rate}
        a,b=(header>>6)&3,(second>>6)&3
        if (a==3)==(b==3):result["channels"]=1 if a==3 else 2
        return result
    return {}

def id3_text_fields(data):
    """Read complete ordinary text frames within an already fetched ID3 prefix."""
    if len(data)<10 or data[:3]!=b"ID3" or data[3] not in (3,4) or data[5] or any(v&128 for v in data[6:10]):
        return {}
    def synchsafe(value):
        return sum(v<<(7*(3-i)) for i,v in enumerate(value))
    end=min(len(data),10+synchsafe(data[6:10]))
    keys={b"TIT2":"title",b"TPE1":"artist",b"TALB":"album",b"TLEN":"durationMs"}
    encodings=("latin-1","utf-16","utf-16-be","utf-8")
    result={}
    pos=10
    while pos+10<=end:
        tag=data[pos:pos+4]
        if not re.fullmatch(b"[A-Z0-9]{4}",tag):break
        raw=data[pos+4:pos+8]
        if data[3]==4 and any(v&128 for v in raw):break
        length=synchsafe(raw) if data[3]==4 else int.from_bytes(raw,"big")
        flags=data[pos+9]
        pos+=10
        if length<=0 or pos+length>end:break
        if tag in keys and not flags and 1<length<=1024 and data[pos]<4:
            try:value=data[pos+1:pos+length].decode(encodings[data[pos]]).split(chr(0))[0].strip()
            except UnicodeError:value=""
            if tag==b"TLEN":
                if re.fullmatch(r"[0-9]{1,8}",value) and 0<int(value)<=86400000:
                    result["durationMs"]=int(value)
            elif 0<len(value)<=256 and value.isprintable():
                result[keys[tag]]=value
        pos+=length
    return result

def range_length(headers,status):
    if status!=206 or headers.get("Content-Encoding","").lower() not in ("","identity"):return 0
    mime=headers.get("Content-Type","").split(";",1)[0].strip().lower()
    if not (mime.startswith("audio/") or mime in ("application/octet-stream","application/ogg","application/x-flac")):return 0
    match=re.fullmatch(r"bytes 0-(\d+)/(\d+)",headers.get("Content-Range","").strip(),re.I)
    if not match:return 0
    end,total=map(int,match.groups())
    return total if 0<=end<RANGE_BYTES and end<total else 0

def archive_file(data,filename):
    rows=data.get("result") if isinstance(data,dict) else None
    if not isinstance(rows,list):return None
    for row in rows:
        if not isinstance(row,dict) or row.get("name")!=filename:continue
        size=positive(row.get("size",""))
        if not size:return None
        md5=str(row.get("md5",""))
        result={"size":size,"md5":md5.lower() if CHECKSUM.fullmatch(md5) else "",
                "durationMs":duration(row.get("length","")),"method":"archive-file-metadata"}
        # Archive.org reports these fields for some exact file entries.
        for key in ("artist","album","title"):
            value=row.get(key)
            if isinstance(value,str) and 0<len(value.strip())<=256:
                result[key]=value.strip()
        bitrate=str(row.get("bitrate","")).strip()
        if re.fullmatch(r"[1-9][0-9]{0,3}",bitrate):
            result["bitrateKbps"]=int(bitrate)
        return result
    return None
def drive_view_size(page,file_id):
    # The public viewer supplies a structured item. Its layout is not a
    # versioned API: require both the exact identity and known field shapes.
    match=re.search(rb"\bitemJson:\s*(?=\[)",page)
    if not match:return 0
    try:
        item=json.JSONDecoder().raw_decode(page[match.end():].decode("utf-8"))[0]
        if (not isinstance(item,list) or len(item)<=34 or item[34][2]!=[file_id]
                or not isinstance(item[11],str) or not item[11].startswith("audio/")
                or not isinstance(item[25],list) or len(item[25])!=3
                or item[25][:2]!=[None,None]):return 0
        size=positive(item[25][2])
        return size if size<=64*1024**3 else 0
    except (ValueError,IndexError,TypeError,KeyError):return 0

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
        self.archive_cache=collections.OrderedDict()
    def request(self,url,method,range_audio=False,viewer=False):
        for hop in range(5):
            host=safe_url(url).hostname
            if viewer and (host!="drive.google.com" or not re.fullmatch(r"/file/d/[A-Za-z0-9_-]+/view",urllib.parse.urlsplit(url).path)):
                raise ValueError("unexpected-viewer-origin")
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
                "Accept":"text/html" if viewer else "application/json" if method=="GET" and not range_audio else "audio/*,application/octet-stream",
                "Accept-Encoding":"identity",**({"Range":f"bytes=0-{RANGE_BYTES-1}"} if range_audio else {})})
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
                if range_audio:
                    # A 200 response may be the whole file or a warning page.
                    # Never read it when requesting a header range.
                    if not range_length(response.headers,status):return status,response.headers,None
                    data=response.read(RANGE_BYTES+1)
                    expected=int(re.fullmatch(r"bytes 0-(\d+)/(\d+)",response.headers.get("Content-Range","").strip(),re.I).group(1))+1
                    if len(data)!=expected or len(data)>RANGE_BYTES:raise ValueError("range-length-mismatch")
                    return status,response.headers,data
                if status!=200:return status,response.headers,None
                if viewer:
                    if not response.headers.get("Content-Type","").lower().startswith("text/html"):
                        return status,response.headers,None
                    page=response.read(512*1024+1)
                    return status,response.headers,page if len(page)<=512*1024 else None
                # Read the archive metadata document.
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
    url=row["url"];p=safe_url(url);archive_result=None
    if p.hostname=="archive.org" and p.path.startswith("/download/"):
        parts=p.path.split("/",3)
        if len(parts)==4:
            identifier=urllib.parse.unquote(parts[2]);filename=urllib.parse.unquote(parts[3])
            meta="https://archive.org/metadata/"+urllib.parse.quote(identifier,safe="")+"/files"
            if meta in client.archive_cache:
                status,data=client.archive_cache[meta]
            else:
                status,_,data=client.request(meta,"GET")
                if status==200:
                    client.archive_cache[meta]=(status,data)
                    if len(client.archive_cache)>32:client.archive_cache.popitem(last=False)
            if status==200:
                result=archive_file(data,filename)
                if result and result["durationMs"]>0:return result,"verified"
                if result and not result["durationMs"]:archive_result=result
            if status in (403,404,429,503):return None,"metadata-http-"+str(status)
    status,headers,_=client.request(url,"HEAD")
    length=head_length(headers,status)
    best=archive_result or ({"size":length,"md5":"","durationMs":0,"method":"audio-header"} if length else None)
    if status in (403,404,429,503):return best,"head-http-"+str(status)
    if status in (200,405,501) and not (status==200 and headers.get("Content-Type","").lower().startswith("text/html")):
        try:
            ranged,h,body=client.request(url,"GET",range_audio=True)
            size=range_length(h,ranged)
            if body is not None and size and (not best or not best["size"] or size==best["size"]):
                tags=id3_text_fields(body)
                ms=audio_duration(body)
                tagged_ms=tags.pop("durationMs",0)
                if not 0<ms<=86400000:ms=0
                best=dict(best or {},size=size,md5=(best or {}).get("md5",""),durationMs=ms,
                          method="verified-audio-header" if ms else "content-range")
                best.update(tags)
                best.update(audio_encoding(body))
                if not ms and tagged_ms:
                    best.update(durationMs=tagged_ms,method="embedded-duration-tag")
        except (RequestLimit,HostPaused,OSError,ValueError):
            pass
    if not best and status==200 and row.get("source")=="bot" and p.hostname=="drive.usercontent.google.com":
        ids=urllib.parse.parse_qs(p.query).get("id",[])
        if len(ids)==1 and ids[0]==row.get("driveId") and re.fullmatch(r"[A-Za-z0-9_-]{10,128}",ids[0]):
            _,_,page=client.request("https://drive.google.com/file/d/"+ids[0]+"/view","GET",viewer=True)
            size=drive_view_size(page,ids[0]) if page else 0
            if size:best={"size":size,"durationMs":0,"method":"public-drive-viewer"}
    if best:return best,"verified" if best["durationMs"] else "size-only"
    if status==200 and headers.get("Content-Type","").lower().startswith("text/html"):return None,"not-an-audio-response"
    return None,"head-http-"+str(status)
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
        candidates=[r for r in catalog if r.get("source")==source and r.get("url") and (not r.get("size") or not r.get("durationMs"))]
        # Never spend every daily run on the same recent size-only rows.
        # Unattempted files first, then oldest attempt, with date priority
        # within each generation. Failed/denied requests retain their cooldown.
        candidates.sort(key=lambda r:(attempts.get(identity(r),{}).get("checkedAt",0),-int(r.get("date") or 0),r["id"]))
        processed=0
        for row in candidates:
            if processed>=per_source or time.monotonic()>=client.deadline:break
            key=identity(row)
            with lock:
                previous_info=observations.get(key,{})
                if (row.get("size") or previous_info.get("size")) and (row.get("durationMs") or previous_info.get("durationMs")):continue
                # Newly discovered/incomplete files get one attempt, followed
                # by a seven-day retry cooldown. Size-only entries stay eligible.
                if now-attempts.get(key,{}).get("checkedAt",0)<7*86400000:continue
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
                if result:
                    old=observations.get(key,{})
                    if old.get("size") and result.get("size") and old["size"]!=result["size"]:
                        old={}
                    if old.get("md5") and result.get("md5") and old["md5"]!=result["md5"]:old={}
                    merged={**old,**base,**result}
                    for field in ("size","durationMs","md5","bitrateKbps","sampleRateHz","channels","codec","artist","album","title"):
                        if not result.get(field) and old.get(field):merged[field]=old[field]
                    evidence=dict(old.get("fieldEvidence",{}))
                    for field in ("size","durationMs","bitrateKbps","sampleRateHz","channels"):
                        if result.get(field):
                            method=result["method"]
                            if method=="embedded-duration-tag" and field=="size":method="content-range"
                            evidence[field]=[result[field],method,checked]
                    if evidence:merged["fieldEvidence"]=evidence
                    observations[key]=merged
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
    assert range_length({"Content-Type":"audio/mpeg","Content-Range":"bytes 0-127/1000"},206)==1000
    assert range_length({"Content-Type":"audio/mpeg","Content-Range":"bytes 0-127/1000"},200)==0
    assert range_length({"Content-Type":"text/html","Content-Range":"bytes 0-127/1000"},206)==0
    mp3=bytearray(256);mp3[:4]=bytes.fromhex("fffb9064")
    mp3[36:40]=b"Xing";mp3[40:44]=(1).to_bytes(4,"big");mp3[44:48]=(1000).to_bytes(4,"big")
    assert audio_duration(mp3)==26122
    assert audio_duration(b"not audio")==0
    item=[None]*35
    item[11]="audio/mpeg";item[25]=[None,None,"1234"];item[34]=[[],None,["file-id"]]
    viewer=b"itemJson: "+json.dumps(item).encode()
    assert drive_view_size(viewer,"file-id")==1234
    assert drive_view_size(viewer,"wrong-file")==0
    assert drive_view_size(viewer[:-9],"file-id")==0
    encoded=bytearray(850)
    encoded[:4]=encoded[417:421]=bytes.fromhex("fffb9064")
    assert audio_encoding(encoded)=={"codec":"MP3","sampleRateHz":44100,"channels":2}
    encoded[417]=0
    assert not audio_encoding(encoded)
    frames=b""
    for field,value in ((b"TLEN","192000"),(b"TPE1","דוגמה"),(b"TALB","אלבום")):
        payload=bytes([3])+value.encode()
        frames+=field+len(payload).to_bytes(4,"big")+bytes(2)+payload
    tag=b"ID3"+bytes([3,0,0,0,0,0,len(frames)])+frames
    assert id3_text_fields(tag)=={"durationMs":192000,"artist":"דוגמה","album":"אלבום"}
    assert "album" not in id3_text_fields(tag[:-1])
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
