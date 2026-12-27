#!/usr/bin/env python3
"""Use source cards, not media downloads, to fill known missing public fields."""
import http.client
import argparse, collections, datetime, email.utils, gzip, hashlib, json, os, pathlib, re, sqlite3, tempfile, time, unittest
from zoneinfo import ZoneInfo
import unicodedata
from urllib.parse import urljoin, urlsplit, parse_qs, unquote, urlencode
from urllib.request import Request, build_opener, HTTPRedirectHandler
from urllib.error import HTTPError
from bs4 import BeautifulSoup

ROOT=pathlib.Path("catalog-seed")
EXT=(".zip",".rar",".7z",".tar",".gz",".tgz",".bz2",".tbz",".tbz2",".xz",".txz",".zst",".tzst",".cab",".arj",".lzma",".lz4",".z")
MIME={".zip":"application/zip",".rar":"application/vnd.rar",".7z":"application/x-7z-compressed",".gz":"application/gzip",".tar":"application/x-tar"}
SIZE=re.compile(r"(?i)(?<![\w.,])([0-9]+(?:[.,][0-9]+)?)\s*(GiB|MiB|KiB|GB|MB|KB|ג\s*[\"״']?\s*[בג]|מ\s*[\"״']?\s*ב|ק\s*[\"״']?\s*ב)(?![\w])")
DURATION=re.compile(r"(?:⏱|(?:משך(?: השמע)?|אורך(?: השמע)?)\s*[:：]?)\s*(\d{1,4}:\d{2}(?:[:.]\d{3}|:\d{2})?)(?![:.\d])")
NIGUN="https://nigun.pages.dev/"
NEWS="https://newsmusic.blogspot.com/"
SHMIL="https://music.newsupdates.click/"
def key(r):return (r.get("source"),r.get("id"),r.get("url"),r.get("revision",""))
def norm(s):
    return " ".join("".join(c if c.isalnum() else " " for c in unicodedata.normalize("NFKD",str(s)).lower() if not unicodedata.category(c).startswith("M")).split())
def size_label(s):
    m=SIZE.search(s or "")
    if not m:return 0
    unit=m[2].lower()[0]; factor={"g":1024**3,"ג":1024**3,"m":1024**2,"מ":1024**2,"k":1024,"ק":1024}[unit]
    return round(float(m[1].replace(",","."))*factor)
def archive_row(row):
    mime=str(row.get("mime","")).split(";",1)[0].lower()
    return (mime in {"application/zip","application/x-zip-compressed","application/vnd.rar","application/x-rar-compressed","application/x-7z-compressed","application/gzip","application/x-gzip","application/x-bzip2","application/x-xz","application/zstd","application/x-tar","application/vnd.ms-cab-compressed","application/x-arj","application/x-lzma","application/x-lz4","application/x-compress"}
            or any(unquote(urlsplit(str(row.get(f,""))).path).lower().endswith(EXT)
                   for f in ("fileName","url","alternateDownloadUrl")))
def missing_fields(row,obs):
    return {field for field,known in (
        ("size",row.get("size") or row.get("sizeEstimate") or obs.get("size")),
        ("durationMs",archive_row(row) or row.get("durationMs") or obs.get("durationMs"))
    ) if not known}
def news_targets(rows,known,limit=12):
    # Search by the actual unresolved row, not a fixed list of examples.
    # Exact media identity is still required before accepting any field.
    urls=[]
    for row in sorted(rows,key=lambda r:(-int(r.get("date") or 0),str(r.get("id","")))):
        if not missing_fields(row,known.get(key(row),{})):continue
        title=str(row.get("title") or row.get("fileName") or "").strip()
        if title:
            url=NEWS+"search?"+urlencode({"q":title})
            if url not in urls:urls.append(url)
        if len(urls)>=limit:break
    return urls
def duration_label(s):
    return re.sub(r"\s*([:.])\s*",r"\1",re.sub(r"[\u200e\u200f\u061c\u202a-\u202e\u2066-\u2069\ufe0f\u200b]","",str(s or "")).replace("\xa0"," ").strip())
def declared_duration(value):
    v=duration_label(value)
    if re.fullmatch(r"\d+(?:\.\d+)?",v):
        n=round(float(v)*1000)
        return n if 0<n<=86400000 else 0
    m=re.fullmatch(r"PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?",v)
    if m:
        n=round((int(m[1] or 0)*3600+int(m[2] or 0)*60+float(m[3] or 0))*1000)
        return n if 0<n<=86400000 else 0
    return duration(v)
def duration(s):
    try:
        s=duration_label(s)
        m=re.fullmatch(r"(\d{1,4}):([0-5]\d)[:.](\d{3})",s)
        if m:
            n=(int(m[1])*60+int(m[2]))*1000+int(m[3])
            return n if 0<n<=86400000 else 0
        m=re.fullmatch(r"(?:(\d{1,2}):)?(\d{1,4}):([0-5]\d)",s)
        if not m or (m[1] and int(m[2])>=60):return 0
        n=(int(m[1] or 0)*3600+int(m[2])*60+int(m[3]))*1000
        return n if 0<n<=86400000 else 0
    except (ValueError,AttributeError):return 0
def archive(url):
    p=urlsplit(url)
    return p.scheme=="https" and p.hostname in ("archive.org","www.archive.org") and p.path.startswith("/download/") and unquote(p.path).lower().endswith(EXT)
def driveid(url):
    p=urlsplit(url)
    if p.hostname not in ("drive.google.com","drive.usercontent.google.com","docs.google.com"):return ""
    m=re.search(r"/file/d/([A-Za-z0-9_-]{10,200})(?:/|$)",p.path)
    return m[1] if m else parse_qs(p.query).get("id",[""])[0]
def nigun_fields(card,row):
    ids={card.get("data-pid","")}
    ids.update(b.get("data-pid","") for b in card.select("button.pp[data-pid]"))
    if len(ids-{""})!=1 or row["id"]!="n:"+next(iter(ids-{""}),""):return {}
    # Require both stable song ID and the same published file URL.
    links=[urljoin(NIGUN,a.get("href","")) for a in card.select("a[href]")]
    if not any(urlsplit(u).scheme=="https" and link_identity(u)==link_identity(row["url"]) for u in links):return {}
    machine=set();visible=set()
    for el in [card]+card.select("[data-duration-ms],[data-duration-seconds],[data-duration],[itemprop=duration],.track-duration,.song-duration,.duration,.mdur,.durchip"):
        ms=el.get("data-duration-ms","")
        if str(ms).isdigit() and 0<int(ms)<=86400000:machine.add(int(ms))
        for attr in ("data-duration-seconds","data-duration"):
            v=declared_duration(el.get(attr,""))
            if v:machine.add(v)
        if el.get("itemprop")=="duration" or {"track-duration","song-duration","duration","mdur","durchip"}.intersection(el.get("class",[])):
            v=declared_duration(el.get("content",el.get("datetime",el.get_text(" ",strip=True))))
            if v:visible.add(v)
    for m in DURATION.finditer(duration_label(card.get_text(" ",strip=True))):
        v=duration(m[1])
        if v:visible.add(v)
    out={};found=machine or visible
    if found and max(found)-min(found)<=1000:out["durationMs"]=max(found)
    n=unique_size(card.get_text(" ",strip=True))
    if n:out["sizeEstimate"]=n
    return out
def link_identity(url):
    did=driveid(url)
    if did:return "drive:"+did
    p=urlsplit(url)
    return (p.hostname or "")+unquote(p.path)+("?" + p.query if p.query else "")
def media_link(url):
    p=urlsplit(url)
    return p.scheme=="https" and (bool(driveid(url)) or unquote(p.path).lower().endswith(EXT+(".mp3",".m4a",".aac",".wav",".ogg",".flac",".opus",".wma")))
def unique_size(text):
    sizes={size_label(m[0]) for m in SIZE.finditer(text or "")}
    sizes.discard(0)
    return next(iter(sizes)) if len(sizes)==1 else 0
def news_fields(post,row):
    identity="drive:"+row["driveId"] if row.get("driveId") else link_identity(row["url"])
    links=[(urljoin(NEWS,a.get("href",a.get("src",""))),a) for a in post.select("a[href],audio[src],source[src]")]
    matching=[a for url,a in links if link_identity(url)==identity]
    if not matching:return {}
    result={}
    body=post.get_text(" ",strip=True)
    media={link_identity(url) for url,a in links if media_link(url)}
    alts=sorted({url for url,a in links if archive(url)})
    archive_labels=any(re.search(r"(?i)zip|זיפ|דחוס",a.get_text(" ",strip=True)) for a in matching) or re.search(r"(?i)(?:קובץ|גודל)\s+(?:קובץ\s+)?(?:זיפ|zip)",body)
    # Two published links to one archive, not two independent tracks.
    if identity.startswith("drive:") and len(alts)==1 and archive_labels and len(media)<=2:
        link=alts[0]
        filename=unquote(urlsplit(link).path.rsplit("/",1)[-1])
        ext=next((e for e in EXT if filename.lower().endswith(e)),"")
        result.update(mime=MIME.get(ext,"application/octet-stream"),fileName=filename,durationMs=0,alternateDownloadUrl=link)
    sizes={unique_size(a.get_text(" ",strip=True)) for a in matching}
    sizes.discard(0)
    if not sizes:
        for a in matching:
            # The text label may sit beside several nested formatting elements.
            # Ascend only while the enclosing element identifies this file alone.
            for parent in a.parents:
                local={link_identity(urljoin(NEWS,x.get("href",x.get("src","")))) for x in parent.select("a[href],audio[src],source[src]") if media_link(urljoin(NEWS,x.get("href",x.get("src",""))))}
                if local!={identity}:break
                value=unique_size(parent.get_text(" ",strip=True))
                if value:
                    sizes.add(value)
                    break
                if parent is post:break
    if not sizes and (len(media)==1 or "alternateDownloadUrl" in result):
        value=unique_size(body)
        if value:sizes.add(value)
    if len(sizes)==1:result["sizeEstimate"]=next(iter(sizes))
    if not archive_row(row) and "alternateDownloadUrl" not in result:
        times=set()
        for a in matching:
            scope=a
            for parent in a.parents:
                local={link_identity(urljoin(NEWS,x.get("href",x.get("src","")))) for x in parent.select("a[href],audio[src],source[src]") if media_link(urljoin(NEWS,x.get("href",x.get("src",""))))}
                if local!={identity}:break
                scope=parent
                if scope is post:break
            for el in [scope]+scope.select("[data-duration-ms],[data-duration],[data-duration-seconds],[itemprop=duration],.duration,.mdur,.durchip"):
                ms=el.get("data-duration-ms","")
                if str(ms).isdigit() and 0<int(ms)<=86400000:times.add(int(ms))
                for attr in ("data-duration-seconds","data-duration"):
                    if el.has_attr(attr):times.add(declared_duration(el[attr]))
                if el.get("itemprop")=="duration" or set(el.get("class",[])) & {"duration","mdur","durchip"}:
                    times.add(declared_duration(el.get("content",el.get("datetime",el.get_text(" ",strip=True)))))
            times.update(duration(m[1]) for m in DURATION.finditer(duration_label(scope.get_text(" ",strip=True))))
        times.discard(0)
        if len(times)==1:result["durationMs"]=next(iter(times))
    return result
class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self,*a,**kw):return None
def get(url):
    p=urlsplit(url)
    if p.scheme!="https" or p.hostname not in ("nigun.pages.dev","newsmusic.blogspot.com","music.newsupdates.click") or p.username or p.password:raise ValueError("Unexpected public page")
    with build_opener(NoRedirect()).open(Request(url,headers={"User-Agent":"MusicUpdater-Catalog/1.0","Accept":"text/html,application/json"}),timeout=12) as r:
        b=r.read(8*1024*1024+1)
        if len(b)>8*1024*1024:raise ValueError("Page too large")
        return b.decode("utf-8")
def cards(payload,source):
    soup=BeautifulSoup(payload,"html.parser")
    if source=="nigun":return soup.select("article.song") or [soup]
    return soup.select(".post-outer") or soup.select(".post") or [soup]
def apply(row,fields,counts):
    for f,v in fields.items():
        if f in ("mime","fileName","alternateDownloadUrl"):
            if row.get(f)!=v:row[f]=v;counts["updated_"+f]+=1
        elif f=="durationMs" and "alternateDownloadUrl" in fields:
            if row.get(f,0):counts["removed_wrong_archive_duration"]+=1
            row[f]=0
        elif v and not row.get(f):
            row[f]=v;counts["recovered_"+f]+=1
            if f=="durationMs":
                checked=int(time.time()*1000)
                row["durationCheckedAt"]=checked
                row.setdefault("fileEvidence",{})[f]=[v,"provider-catalog-metadata",checked]
def nigun_size(url,opener):
    target=urlsplit(url)
    if (target.scheme!="https" or target.netloc!="nigun.pages.dev" or
            not re.fullmatch(r"/(?:d/[A-Za-z0-9_-]+|dl/[A-Za-z0-9_-]+/[0-9]+)/[^/]+",target.path)):
        return 0
    req=Request(url,method="HEAD",headers={"User-Agent":"MusicUpdater-Catalog/1.0","Accept-Encoding":"identity"})
    with opener.open(req,timeout=8) as response:
        h=response.headers
        if (response.status!=200 or response.geturl()!=url or not h.get_content_type().startswith("audio/")
                or h.get("Content-Encoding","identity").lower()!="identity" or h.get("Content-Range")
                or len(h.get_all("Content-Length",[]))!=1):
            return 0
        size=int(h["Content-Length"])
        return size if 0<size<=64*1024**3 else 0

def measure_nigun(doc,known,counts,paused=0):
    now=int(time.time()*1000)
    pauses=doc.setdefault("recentMediaRetryAt",{})
    if max(paused,int(pauses.get("nigun",0)))>now:
        counts["liveCooldown"]+=1
        return
    opener=build_opener(NoRedirect())
    deadline=time.monotonic()+140
    for row in sorted((r for r in doc["items"] if r["source"]=="nigun"),
                      key=lambda r:(r.get("sizeProbeAt",0),-int(r.get("date") or 0))):
        if row.get("size") or known.get(key(row),{}).get("size") or archive_row(row):continue
        if counts["secondaryRequests"]>=120 or time.monotonic()>=deadline:break
        counts["secondaryRequests"]+=1
        row["sizeProbeAt"]=now
        try:
            n=nigun_size(row["url"],opener)
            if n:
                row["size"]=n
                row["sizeCheckedAt"]=now
                row.setdefault("fileEvidence",{})["size"]=[n,"provider-catalog-metadata",now]
                row.pop("sizeProbeAt",None)
                counts["recovered_size"]+=1
            else:counts["noExactHeader"]+=1
        except HTTPError as exc:
            counts["http_"+str(exc.code)]+=1
            retry=exc.headers.get("Retry-After","")
            if exc.code in (401,403,429,503) or retry:
                until=now+3600000
                try:
                    delay=now+int(retry)*1000 if retry.isdecimal() else int(email.utils.parsedate_to_datetime(retry).timestamp()*1000)
                    until=max(until,delay)
                except (ValueError,TypeError,OverflowError,AttributeError):pass
                pauses["nigun"]=until
                break
        except (OSError,ValueError,http.client.HTTPException):
            counts["unavailable"]+=1
        time.sleep(.35)

def run(snapshot,inventory,history,report,allow_live=True,pauses=None):
    doc=json.loads(snapshot.read_text())
    old=json.loads(gzip.decompress(inventory.read_bytes()))
    known={key(r):r for r in old["observations"]}
    rows=doc["items"]
    only=os.environ.get("CATALOG_REFRESH_ONLY","")
    recovery=os.environ.get("CATALOG_RECOVER_SOURCES","")
    def selected(source):
        return (not only or source==only) and (not recovery or source in recovery.split(","))
    pauses=dict(pauses or {})
    # Honor the latest catalog-request cooldown as well as the independent
    # media scanner's recorded deadline, including a failure in this run.
    for source,audit in doc.get("weeklyAudit",{}).items():
        pauses[source]=max(int(pauses.get(source,0)),int(audit.get("retryAt",0)))
    counts=collections.defaultdict(collections.Counter)
    missing=collections.defaultdict(list)
    for r in rows:
        source=r["source"];o=known.get(key(r),{})
        if source not in ("news","nigun","shmil") or not selected(source):continue
        c=counts[source];c["rows"]+=1
        if missing_fields(r,o):missing[source].append(r)
    nindex={r["id"]:r for r in missing["nigun"]}
    dindex=collections.defaultdict(list)
    for r in missing["news"]:
        ident="drive:"+r["driveId"] if r.get("driveId") else link_identity(r["url"])
        dindex[ident].append(r)
    sindex={r["id"]:r for r in missing["shmil"]}
    # Shmil already stores the published rounded label; do not discard 210
    # usable values because the exact byte count has not been downloaded.
    def shmil(raw):
        r=sindex.get("shmil:"+str(raw.get("id","")))
        if not r:return
        links=[urljoin(SHMIL,raw.get(f) or "") for f in ("download_url","play_url")]
        if not any(u==r["url"] or (driveid(u) and driveid(u)==driveid(r["url"])) for u in links):return
        n=size_label(str(raw.get("file_size") or raw.get("artist") or ""))
        if n:apply(r,{"sizeEstimate":n},counts["shmil"])
    def process(payload,source):
        for card in cards(payload,source):
            if source=="nigun":
                ids={card.get("data-pid","")}|{b.get("data-pid","") for b in card.select("[data-pid]")}
                for ident in ids-{""}:
                    r=nindex.get("n:"+ident)
                    if r:
                        pending=missing_fields(r,known.get(key(r),{}))
                        fields=nigun_fields(card,r)
                        apply(r,{f:v for f,v in fields.items() if ("size" if f=="sizeEstimate" else f) in pending},counts[source])
            else:
                for a in card.select("a[href],audio[src],source[src]"):
                    ident=link_identity(urljoin(NEWS,a.get("href",a.get("src",""))))
                    for r in dindex.get(ident,[]):apply(r,news_fields(card,r),counts[source])
    if history.is_file():
        with tempfile.TemporaryDirectory() as td:
            p=pathlib.Path(td,"history.db")
            p.write_bytes(gzip.decompress(history.read_bytes()))
            with sqlite3.connect(p) as con:
                for source,payload in con.execute("SELECT source,payload FROM records WHERE source IN ('news','nigun','shmil')"):
                    if source=="shmil":shmil(json.loads(payload))
                    elif source=="nigun":
                        # Avoid parsing thousands of cards with no target PID.
                        if any(ident[2:] in payload for ident in nindex):process(payload,source)
                    elif dindex:process(payload,source)
    if allow_live:
        if not selected("news"):pass
        elif int(pauses.get("news",0))<=int(time.time()*1000):
            # Retained source cards were tried first; only still missing rows need a request.
            targets=news_targets(missing["news"],known,limit=2) if not recovery else []
            for url in targets:
                if not any(missing_fields(r,known.get(key(r),{})) for r in missing["news"]):break
                try:process(get(url),"news");counts["news"]["publicPages"]+=1
                except (OSError,ValueError) as e:
                    counts["news"]["pageUnavailable"]+=1
                    if isinstance(e,HTTPError) and (e.code in (401,403,429) or e.headers.get("Retry-After")):break
                time.sleep(.5)
        else:counts["news"]["liveCooldown"]=1
        # HEAD inspects only the exact published link. Never fetch a media body.
        if selected("nigun"):measure_nigun(doc,known,counts["nigun"],int(pauses.get("nigun",0)))
        # The full Shmil list has already been parsed by the primary scanner.
        if selected("shmil"):counts["shmil"]["secondaryRequests"]=0
    # Candidate alternates only: no claim that a title match proves same bytes.
    index=collections.defaultdict(list)
    for r in rows:
        o=known.get(key(r),{})
        if (r.get("durationMs") or o.get("durationMs")) and (r.get("size") or o.get("size")):
            title=norm(re.sub(r"(?i)\.(mp3|m4a|wav|flac|aac|ogg|opus)$","",r.get("title","")))
            if title:index[title].append(r)
    candidates=[]
    for source in ("nigun","shmil"):
        for r in missing[source]:
            title=norm(re.sub(r"(?i)\.(mp3|m4a|wav|flac|aac|ogg|opus)$","",r.get("title","")))
            artist=norm(r.get("artist",""))
            options=[x for x in index[title] if key(x)!=key(r) and artist and norm(x.get("artist",""))==artist]
            if options:
                candidates.append({"source":source,"id":r["id"],"alternatives":[{"source":x["source"],"id":x["id"]} for x in options]})
                counts[source]["duplicateCandidates"]+=1
    for source,group in missing.items():
        for r in group:
            o=known.get(key(r),{});c=counts[source]
            if archive_row(r):c["durationNotApplicable"]+=1
            elif not (r.get("durationMs") or o.get("durationMs")):c["missingDuration"]+=1
            if r.get("size") or o.get("size"):c["exactSizeKnown"]+=1
            elif r.get("sizeEstimate"):c["publishedSizeKnown"]+=1
            else:c["missingAnySize"]+=1
    snapshot.write_text(json.dumps(doc,ensure_ascii=False,separators=(",",":")),encoding="utf-8")
    unresolved=[{"id":r["id"],"title":r.get("title",""),"url":r["url"],"date":r.get("date",0),"missing":sorted(missing_fields(r,known.get(key(r),{})))} for r in missing["nigun"] if missing_fields(r,known.get(key(r),{}))]
    cutoff=int(time.time()*1000)-14*86400000
    recent={}
    for source,group in missing.items():
        recent[source]=[{"id":r["id"],"date":r.get("date",0),"missing":sorted(missing_fields(r,known.get(key(r),{})))} for r in group if int(r.get("date") or 0)>=cutoff and missing_fields(r,known.get(key(r),{}))]
    out={"sources":counts,"nigunUnresolved":unresolved,"recentUnresolved":recent,"duplicateCandidates":candidates,"mediaDownloads":0,"checkedAt":int(time.time()*1000)}
    report.write_text(json.dumps(out,ensure_ascii=False,indent=2),encoding="utf-8")
    print(json.dumps({"sources":counts,"mediaDownloads":0},ensure_ascii=False))
class Tests(unittest.TestCase):
    def test_nigun_headers_require_audio_and_exact_length(self):
        from unittest.mock import MagicMock
        from email.message import Message
        op=MagicMock()
        url=NIGUN+"dl/sample/0/title.mp3"
        reply=op.open.return_value.__enter__.return_value
        reply.geturl.return_value=url
        reply.status=200
        reply.headers=Message()
        reply.headers["Content-Type"]="audio/mpeg"
        reply.headers["Content-Length"]="130042"
        self.assertEqual(nigun_size(url,op),130042)
        self.assertEqual(op.open.call_args.args[0].get_method(),"HEAD")
        reply.read.assert_not_called()
        reply.headers.replace_header("Content-Type","text/html")
        self.assertEqual(nigun_size(url,op),0)
        reply.headers.replace_header("Content-Type","audio/mpeg")
        reply.headers["Content-Encoding"]="gzip"
        self.assertEqual(nigun_size(url,op),0)
        self.assertEqual(nigun_size("https://other.example/d/sample/name.mp3",op),0)

    def test_missing_nigun_size_only_and_cooldown(self):
        from unittest.mock import patch
        row=dict(source="nigun",id="n:sample",url=NIGUN+"d/sample/file.mp3",durationMs=60000)
        doc=dict(items=[row])
        with patch.dict(measure_nigun.__globals__,{"nigun_size":lambda *_:7400123}):
            counts=collections.Counter()
            measure_nigun(doc,{},counts,10**15)
            self.assertNotIn("size",row)
            measure_nigun(doc,{},counts)
            measure_nigun(doc,{},counts)
            self.assertEqual(counts["secondaryRequests"],1)
            self.assertEqual(row["size"],7400123)
            self.assertEqual(row["durationMs"],60000)
            self.assertEqual(row["fileEvidence"]["size"][0],row["size"])

    def test_duration_fraction_not_hours(self):
        self.assertEqual(duration("03:48:220"),228220)
        self.assertEqual(duration("03:48.220"),228220)
        self.assertEqual(duration("1:02:03"),3723000)
        self.assertEqual(duration("03:48:9999"),0)
    def test_nigun_visible_duration(self):
        row={"id":"n:123","url":NIGUN+"d/song.mp3"}
        card=cards('<article class="song" data-pid="123"><a href="/d/song.mp3">Download</a><span>⏱ 4:34 · 10.5MB</span></article>',"nigun")[0]
        self.assertEqual(nigun_fields(card,row),{"durationMs":274000,"sizeEstimate":11010048})
        self.assertFalse(nigun_fields(card,dict(row,id="n:456")))
    def test_nigun_nested_visible_and_conflicting_metadata(self):
        row={"id":"n:123","url":NIGUN+"d/song.mp3"}
        prefix='<article class="song" data-pid="123"><a href="/d/song.mp3">Download</a>'
        def parse(fragment):return nigun_fields(cards(prefix+fragment+'</article>',"nigun")[0],row)
        self.assertEqual(parse('<span>⏱\ufe0f\u200f 4 : 34</span>')["durationMs"],274000)
        self.assertEqual(parse('<span data-duration-ms="228220"></span>')["durationMs"],228220)
        self.assertEqual(parse('<time itemprop="duration" datetime="PT4M34S"></time>')["durationMs"],274000)
        self.assertNotIn("durationMs",parse('<span>⏱ 4:34 · ⏱ 6:20</span>'))
        self.assertFalse(nigun_fields(cards(prefix+'</article>',"nigun")[0],dict(row,url=NIGUN+"d/other.mp3")))
    def test_news_durations_are_scoped(self):
        a="https://archive.org/download/test/a.mp3"
        b="https://archive.org/download/test/b.mp3"
        post=cards('<div class="post-outer"><p><a href="'+a+'">A</a> משך 4:23 · 8 MB</p><p><a href="'+b+'" data-duration="211">B</a></p></div>',"news")[0]
        self.assertEqual(news_fields(post,{"url":a})["durationMs"],263000)
        self.assertEqual(news_fields(post,{"url":b})["durationMs"],211000)
        shared=cards('<div class="post-outer">משך 3:11 <a href="'+a+'">A</a><a href="'+b+'">B</a></div>',"news")[0]
        self.assertNotIn("durationMs",news_fields(shared,{"url":a}))
    def test_news_album(self):
        row={"url":"https://drive.google.com/file/d/abcdefghij/view"}
        post=cards('<div class="post-outer">גודל קובץ זיפ: 72 מ"ב <a href="https://drive.google.com/file/d/abcdefghij/view">ZIP</a><a href="https://archive.org/download/test/album.zip">Download</a></div>',"news")[0]
        self.assertEqual(news_fields(post,row)["sizeEstimate"],72*1024**2)
        self.assertEqual(news_fields(post,row)["alternateDownloadUrl"],"https://archive.org/download/test/album.zip")
    def test_news_single_audio_size(self):
        url="https://archive.org/download/test/track.mp3"
        post=cards('<div class="post-outer">גודל הקובץ: 8.4 MB <a href="'+url+'">Download</a></div>',"news")[0]
        self.assertEqual(news_fields(post,{"url":url})["sizeEstimate"],round(8.4*1024**2))
    def test_multiple_files_not_given_the_same_post_size(self):
        a="https://archive.org/download/test/a.mp3"
        b="https://archive.org/download/test/b.mp3"
        post=cards('<div class="post-outer">8 MB <a href="'+a+'">A</a><a href="'+b+'">B</a></div>',"news")[0]
        self.assertNotIn("sizeEstimate",news_fields(post,{"url":a}))
    def test_size(self):
        self.assertEqual(size_label("גודל הקובץ: 7.3 MB"),7654605)
        self.assertEqual(size_label("7.3 MiB"),7654605)
        self.assertEqual(size_label("7.3MBps"),0)
        self.assertEqual(unique_size("8 MB / 8.0 MiB"),8*1024**2)
    def test_nested_news_label_is_bound_to_one_file(self):
        a="https://archive.org/download/test/a.mp3"
        b="https://archive.org/download/test/b.mp3"
        post=cards('<div class="post-outer"><div><span><a href="'+a+'">A</a></span><span>8 MB</span></div><div><b><a href="'+b+'">B</a></b><span>6 MiB</span></div></div>',"news")[0]
        self.assertEqual(news_fields(post,{"url":a})["sizeEstimate"],8*1024**2)
        self.assertEqual(news_fields(post,{"url":b})["sizeEstimate"],6*1024**2)
    def test_only_unresolved_identity_gets_search(self):
        complete={"source":"news","id":"c","url":"https://archive.org/download/test/c.mp3","title":"complete","size":123,"durationMs":1000}
        missing=dict(complete,id="m",title="actual missing",size=0)
        self.assertEqual(missing_fields(missing,{}),{"size"})
        self.assertEqual(news_targets([complete,missing],{}),[NEWS+"search?"+urlencode({"q":"actual missing"})])
        self.assertEqual(news_targets([complete,missing],{key(missing):{"size":321}}),[])
    def test_archive_is_not_any_alternate_link(self):
        row={"url":"https://example.invalid/a.mp3","alternateDownloadUrl":"https://example.invalid/b.mp3","size":100}
        self.assertEqual(missing_fields(row,{}),{"durationMs"})
        self.assertFalse(missing_fields(dict(row,alternateDownloadUrl="https://example.invalid/a.tar.xz"),{}))
        self.assertFalse(missing_fields(dict(row,mime="application/x-7z-compressed"),{}))
if __name__=="__main__":
    if "--self-test" in __import__("sys").argv:unittest.main(argv=["test"])
    else:
        p=argparse.ArgumentParser();p.add_argument("--snapshot",type=pathlib.Path,required=True);p.add_argument("--inventory",type=pathlib.Path,required=True);p.add_argument("--report",type=pathlib.Path,required=True);p.add_argument("--local-only",action="store_true");p.add_argument("--pauses",default="{}");a=p.parse_args()
        run(a.snapshot,a.inventory,ROOT/"history-index-20261203.db.gz",a.report,not a.local_only,json.loads(a.pauses))
