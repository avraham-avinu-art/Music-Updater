#!/usr/bin/env python3
"""Temporary audio-edition discovery through official YouTube API. No media downloads or permanent source-file measurement substitution."""
import argparse, collections, datetime as dt, gzip, hashlib, html, json
import os, pathlib, re, sys, time, unicodedata, unittest
from html.parser import HTMLParser
from email.utils import parsedate_to_datetime
from zoneinfo import ZoneInfo
from urllib.parse import urlencode, urlparse, unquote
from urllib.request import Request, urlopen
from urllib.error import HTTPError, URLError

SOURCES=("news","nigun","shmil","bot")
ROOT=pathlib.Path("catalog-seed")
OUT=pathlib.Path(os.environ.get("YOUTUBE_EVIDENCE_PATH",str(ROOT/"youtube-metadata.json.gz")))
REPORT=pathlib.Path(os.environ.get("YOUTUBE_REPORT_PATH","youtube-metadata-report.json"))
EXT=re.compile(r"\.(mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff|alac)$",re.I)
ARCHIVE=re.compile(r"\.(zip|rar|7z|tar|gz|tgz|bz2|xz|zst|cab|arj|lzma|lz4|tbz2|txz|tzst)$",re.I)
ID=re.compile(r"[A-Za-z0-9_-]{11}")
LIMIT=15*1024*1024
SCANNER_REVISION=4
DAILY_SEARCH_LIMIT=85
AUDIO_MARKER=re.compile(r"\b(?:official audio|audio only|official song audio)\b|אודיו רשמי|שמע בלבד",re.I)
VIDEO_MARKER=re.compile(r"\b(?:official (?:music )?video|music video|lyric video|visualizer|music clip)\b|קליפ|וידאו",re.I)
def pacific_day():
    return dt.datetime.now(ZoneInfo("America/Los_Angeles")).date().isoformat()
def retry_deadline(value, now=None):
    now=int(time.time()*1000) if now is None else now
    try:
        seconds=int(value)
        if seconds>=0:return now+max(60,seconds)*1000
    except (ValueError,TypeError):pass
    try:return max(now+60000,int(parsedate_to_datetime(value).timestamp()*1000))
    except (ValueError,TypeError,OverflowError):return now+24*60*60*1000
class ProviderStop(Exception):
    def __init__(self,reason,retry_at=0):
        super().__init__(reason)
        self.retry_at=retry_at
def key(r): return tuple(r.get(x,"") for x in ("source","id","url","revision"))
def norm(s):
    s=unicodedata.normalize("NFKD",html.unescape(str(s or ""))).casefold()
    return " ".join("".join(c if c.isalnum() else "" if unicodedata.category(c).startswith("M") else " " for c in s).split())
def pair(r):
    title=EXT.sub("",str(r.get("title") or r.get("fileName") or "").strip())
    artist=str(r.get("artist") or "").strip()
    title=re.sub(r"\s+[–—־]\s+", " - ",title)
    title=re.sub(r"(?i)\s+windos\.co(?:\.il)?$", "",title)
    if artist and " - " in title:
        prefix,rest=title.split(" - ",1)
        clean=re.sub(r"^\d{1,3}[. )_-]+","",prefix)
        if norm(clean)==norm(artist) or norm(clean).startswith(norm(artist)+" "):
            # Preserve the full credit for collaborations.
            if norm(clean)==norm(artist) or re.search(r"[&,]|\sעם\s",clean):
                artist,title=clean,rest
    if " - " in title:
        a,t=title.split(" - ",1)
        if not artist or norm(a)==norm(artist): artist,title=a,t
    a,t=norm(artist),norm(title)
    return (a,t) if a and t and len(a)>=2 and len(t)>=2 else None
def archive(r):
    return bool(ARCHIVE.search(str(r.get("fileName") or "")) or ARCHIVE.search(unquote(urlparse(r.get("url","")).path)) or
                str(r.get("mime","")).split(";")[0] in {"application/zip","application/x-zip-compressed","application/x-rar-compressed","application/vnd.rar","application/x-7z-compressed","application/gzip","application/x-gzip","application/x-bzip2","application/x-xz","application/zstd","application/x-tar","application/vnd.ms-cab-compressed","application/x-arj","application/x-lzma","application/x-lz4","application/x-compress"})
def exact_day(r):
    d=r.get("date",0)
    if type(d) is not int or d<=0: return ""
    if r.get("dateKind") not in ("publication","drive-created","source-upload","external-release","user-approved"): return ""
    day=ms_day(d)
    return day if not r.get("dateEnd") or ms_day(r["dateEnd"])==day else ""
def ms_day(d):
    try: return dt.datetime.fromtimestamp(d/1000,ZoneInfo("Asia/Jerusalem")).date().isoformat()
    except (ValueError,OverflowError,OSError,TypeError): return ""
def iso_day(v):
    try:
        day=dt.date.fromisoformat(str(v)[:10])
        return day.isoformat() if dt.date(2005,2,14)<=day<=dt.date.today() else ""
    except ValueError: return ""
def upload_day(r,o):
    for item in (r,o):
        if item.get("dateKind") in ("drive-created","source-upload") and exact_day(item): return exact_day(item)
        if type(item.get("driveUploadDate")) is int and item["driveUploadDate"]>0: return ms_day(item["driveUploadDate"])
    return ""
def missing(r,o):
    return (not archive(r) and not (r.get("durationMs") or o.get("durationMs")),
            not (exact_day(r) or upload_day(r,o)))
def dur(v):
    m=re.fullmatch(r"PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?",str(v))
    if not m:return 0
    h,mi,s=(int(x or 0) for x in m.groups())
    d=(h*3600+mi*60+s)*1000
    return d if 0<d<=86400000 else 0
def clock(v):
    try:
        p=[int(x) for x in v.split(":")]
        if len(p) not in (2,3) or any(x<0 for x in p) or any(x>=60 for x in p[1:]): return 0
        n=0
        for x in p:n=n*60+x
        return 1000*n if 0<n<=86400 else 0
    except (AttributeError,ValueError):return 0
def text(o):
    if isinstance(o,str): return o
    if not isinstance(o,dict):return ""
    return o.get("simpleText") or "".join(x.get("text","") for x in o.get("runs",[]))
def strip_decorations(s):
    # Strip ONLY presentation labels, not live/remix/acoustic/version/cover labels.
    s=re.sub(r"\s*[\(\[]\s*(?:official (?:song )?audio|audio only|אודיו רשמי|שמע בלבד)\s*[\)\]]\s*$","",s,flags=re.I)
    s=re.sub(r"\s*(?:[-–—|:]\s*|\s+)(?:official (?:song )?audio|audio only|אודיו רשמי|שמע בלבד)\s*$","",s,flags=re.I)
    return norm(s)
def edition_label(label):
    # Keep all other words, including event names, years and remix credits.
    label=re.sub(r"\b(?:קולו(?:לו)*לם|קולולם|שירת המונים|בהופעה חיה|הופעה חיה|בהופעה|הופעה|לייב|live in concert|in concert)\b","live",label)
    return re.sub(r"\b(?:ווקאלי|ווקלי|וקאלי|אקפלה|א קפלה|a capella|acapella|a cappella)\b","vocal",label)
def match(p,title,owner):
    a,t=p
    title=html.unescape(title)
    if VIDEO_MARKER.search(title):return False
    n=strip_decorations(title)
    channel=norm(re.sub(r"\s*-\s*Topic\s*$","",owner or "",flags=re.I))
    def exact(label):
        return any(edition_label(label)==edition_label(x) for x in (a+" "+t,t+" "+a)) or (edition_label(label)==edition_label(t) and channel==a)
    if exact(n):return True
    # Bilingual titles must include a complete Hebrew identity and an
    # English credit with no alternate edition markers.
    parts=re.split(r"\s*[|｜]\s*",title)
    if len(parts)!=2 or not re.search("[א-ת]",a+t):return False
    for label,translation in (parts,parts[::-1]):
        if (exact(strip_decorations(label)) and re.search("[a-z]",translation,re.I)
                and not re.search("[א-ת]",translation)
                and not re.search(r"\b(live|concert|acapella|cappella|capella|vocal|vocals|unplugged|cover|version|edit|remix|mix|acoustic|karaoke|instrumental|sped|slowed|medley|preview|demo)\b",translation,re.I)):
            return True
    return False
def walk(x):
    if isinstance(x,dict):
        if isinstance(x.get("videoRenderer"),dict): yield x["videoRenderer"]
        for v in x.values(): yield from walk(v)
    elif isinstance(x,list):
        for v in x: yield from walk(v)
def assigned_json(page,name):
    # Parse actual inline JSON assignments; never execute scripts or solve challenges.
    pat=re.compile(r"(?:\b(?:var|let|const)\s+"+re.escape(name)+r"|window\[\s*['\"]"+re.escape(name)+r"['\"]\s*\]|(?<![\w.])"+re.escape(name)+r")\s*=\s*(?=\{)")
    for script in re.finditer(r"<script\b[^>]*>(.*?)</script\s*>",page,re.I|re.S):
        body=script[1]
        for m in pat.finditer(body):
            try: raw,_=json.JSONDecoder().raw_decode(body[m.end():])
            except ValueError:continue
            if isinstance(raw,dict) and raw:return raw
    return None
def parse_results(page):
    raw=assigned_json(page,"ytInitialData")
    if raw is None:raise ProviderStop("public-search-metadata-unavailable-or-invalid")
    result=[]
    for r in walk(raw):
        vid=r.get("videoId","")
        if not ID.fullmatch(vid):continue
        result.append({"id":vid,"title":text(r.get("title")),"owner":text(r.get("ownerText") or r.get("shortBylineText")),
                       "durationMs":clock(text(r.get("lengthText")))})
    return list({r["id"]:r for r in result}.values())[:25]
class Metas(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True);self.values=collections.defaultdict(set)
    def handle_starttag(self,tag,attrs):
        if tag!="meta":return
        d=dict(attrs)
        if d.get("itemprop") and d.get("content"):self.values[d["itemprop"]].add(d["content"])
    def one(self,k):
        v=self.values[k];return next(iter(v)) if len(v)==1 else ""
def watch_metadata(page,expected_id):
    parser=Metas();parser.feed(page)
    raw=assigned_json(page,"ytInitialPlayerResponse") or {}
    details=raw.get("videoDetails") or {}
    micro=(raw.get("microformat") or {}).get("playerMicroformatRenderer") or {}
    play=raw.get("playabilityStatus") or {}
    if play.get("status") and play["status"]!="OK":return None,"watch-unavailable"
    if details.get("isLiveContent") or details.get("isLive"):return None,"watch-live"
    if (details.get("videoId") or parser.one("videoId"))!=expected_id:
        return None,"watch-identity-unverified"
    lengths=set()
    for value in (details.get("lengthSeconds"),micro.get("lengthSeconds")):
        if str(value).isdigit() and 0<int(value)<=86400:lengths.add(int(value)*1000)
    length=dur(parser.one("duration"))
    if length:lengths.add(length)
    if not lengths:return None,"watch-duration-missing"
    if max(lengths)-min(lengths)>1000:return None,"watch-duration-conflict"
    def day(*values):
        valid={iso_day(v) for v in values if iso_day(v)}
        return next(iter(valid)) if len(valid)==1 else ""
    return {"durationMs":max(lengths),"publishedDay":day(micro.get("publishDate"),parser.one("datePublished")),
            "uploadDay":day(micro.get("uploadDate"),parser.one("uploadDate")),
            "title":details.get("title",""),"owner":details.get("author","")},"watch-verified"
def audio_kind(snippet):
    title=snippet.get("title","")
    owner=snippet.get("channelTitle","")
    description=snippet.get("description","")
    if VIDEO_MARKER.search(title):return ""
    if snippet.get("liveBroadcastContent","none")!="none":return ""
    if re.search(r"\s*-\s*Topic\s*$",owner,re.I) and "Provided to YouTube by" in description and "Auto-generated by YouTube" in description:
        return "auto-generated-audio-track"
    if AUDIO_MARKER.search(title):
        return "explicit-audio-label"
    return ""

class Client:
    def __init__(self):
        self.api=os.environ.get("YOUTUBE_API_KEY","").strip()
        self.requests=0;self.last=0;self.diagnostics=collections.Counter();self.search_calls=0
    def get(self,url):
        time.sleep(max(0,1.5-(time.monotonic()-self.last)))
        self.requests+=1;self.last=time.monotonic()
        try:
            with urlopen(Request(url,headers={"User-Agent":"Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36","Accept-Language":"he,en;q=0.8"}),timeout=25) as f:
                if urlparse(f.geturl()).hostname not in ("www.youtube.com","youtube.com","www.googleapis.com"):
                    raise ProviderStop("provider-redirect-or-consent")
                raw=f.read(LIMIT+1)
                if len(raw)>LIMIT:raise ProviderStop("metadata-response-too-large")
                return raw.decode("utf-8","replace")
        except HTTPError as e:
            raise ProviderStop("provider-http-"+str(e.code),retry_deadline(e.headers.get("Retry-After")) if e.code==429 else 0) from None
        except (URLError,TimeoutError,OSError):
            raise ProviderStop("provider-network-error") from None
    def request_api(self,resource,params):
        return json.loads(self.get("https://www.googleapis.com/youtube/v3/"+resource+"?"+urlencode({**params,"key":self.api})))
    def search(self,p):
        q=" ".join(p)
        if self.api:
            self.search_calls+=1
            r=self.request_api("search",{"part":"snippet","type":"video","q":q,"maxResults":50,"safeSearch":"strict","relevanceLanguage":"he","videoCategoryId":"10"})
            self.diagnostics["searchQueries"]+=1
            self.diagnostics["searchVideoResults"]+=len(r.get("items",[]))
            hits=[]
            for x in r.get("items",[]):
                s=x["snippet"];v=x["id"].get("videoId","")
                if ID.fullmatch(v) and s.get("liveBroadcastContent","none")=="none" and match(p,s.get("title",""),s.get("channelTitle","")):hits.append(v)
            self.diagnostics["exactTitleCandidates"]+=len(hits)
            if not hits:
                self.diagnostics["noTitleMatch"]+=1
                return []
            videos=self.request_api("videos",{"part":"snippet,contentDetails","id":",".join(dict.fromkeys(hits))})
            result=[]
            for v in videos.get("items",[]):
                sn=v.get("snippet",{})
                kind=audio_kind(sn)
                if not kind:
                    self.diagnostics["not-explicit-audio"]+=1
                    continue
                if not ID.fullmatch(v.get("id","")) or not match(p,sn.get("title",""),sn.get("channelTitle","")):continue
                result.append({"id":v["id"],"title":sn["title"],"owner":sn["channelTitle"],"durationMs":dur(v["contentDetails"]["duration"]),
                    "publishedDay":iso_day(sn.get("publishedAt")),"uploadDay":"","method":"youtube-data-api","audioKind":kind})
            return result
        candidates=parse_results(self.get("https://www.youtube.com/results?"+urlencode({"search_query":q})))
        self.diagnostics["searchQueries"]+=1
        self.diagnostics["searchVideoResults"]+=len(candidates)
        if not candidates:self.diagnostics["emptySearchResults"]+=1
        hits=[x for x in candidates if match(p,x["title"],x["owner"])]
        self.diagnostics["exactTitleCandidates"]+=len(hits)
        if len(hits)>5:
            self.diagnostics["tooManyCandidates"]+=1;return []
        result=[]
        for x in hits:
            self.diagnostics["watchRequests"]+=1
            page=self.get("https://www.youtube.com/watch?"+urlencode({"v":x["id"]}))
            info,reason=watch_metadata(page,x["id"])
            self.diagnostics[reason]+=1
            if not info:continue
            if info["title"] and not match(p,info["title"],info["owner"] or x["owner"]):
                self.diagnostics["watchTitleMismatch"]+=1;continue
            if x["durationMs"] and abs(info["durationMs"]-x["durationMs"])>1000:
                self.diagnostics["searchWatchLengthMismatch"]+=1;continue
            if not (info["publishedDay"] or info["uploadDay"]):self.diagnostics["watchDateMissing"]+=1
            result.append({**x,**info,"title":info["title"] or x["title"],"owner":info["owner"] or x["owner"],"method":"youtube-public-page"})
        return result
def choose(p,hits):
    hits=[h for h in hits if match(p,h["title"],h["owner"]) and h["durationMs"]>0]
    if not hits:return None,"no-exact-result"
    values={h["durationMs"] for h in hits}
    if max(values)-min(values)>5000:return None,"conflicting-audio-lengths"
    # Retain one coherent video, not the date from one and duration from another.
    hit=min(hits,key=lambda h:(h.get("uploadDay") or h.get("publishedDay") or "9999",h["id"]))
    return {**hit,"matchingVideos":len(hits),"otherVideoIds":[h["id"] for h in hits if h["id"]!=hit["id"]]},"matched-video"
def load(p,default):
    return json.loads(gzip.decompress(p.read_bytes())) if p.exists() else default
def write(p,data):
    p.parent.mkdir(parents=True,exist_ok=True)
    tmp=p.with_suffix(p.suffix+".tmp")
    tmp.write_bytes(gzip.compress(json.dumps(data,ensure_ascii=False,sort_keys=True,separators=(",",":")).encode(),mtime=0))
    tmp.replace(p)
def compare(hit,refs):
    day=hit.get("uploadDay") or hit.get("publishedDay")
    result=[]
    for ref in refs:
        for d in (exact_day(ref),):
            if d and day:
                delta=(dt.date.fromisoformat(day)-dt.date.fromisoformat(d)).days
                result.append({"source":ref["source"],"id":ref["id"],"dateKind":ref["dateKind"],"date":d,"deltaDays":delta})
    return result
def main():
    ap=argparse.ArgumentParser()
    ap.add_argument("--snapshot",type=pathlib.Path,required=True)
    ap.add_argument("--inventory",type=pathlib.Path,required=True)
    ap.add_argument("--seconds",type=int,default=12600)
    ap.add_argument("--limit",type=int,default=0)
    args=ap.parse_args()
    if not os.environ.get("YOUTUBE_API_KEY","").strip():
        raise SystemExit("Official YouTube Data API key required; public requests disabled after HTTP 429")
    rows=load(args.snapshot,{})["items"]
    obs={key(r):r for r in load(args.inventory,{})["observations"]}
    prior=load(OUT,{"version":1,"records":[],"queries":{}})
    # Retain positive observations; retry old negatives once with the corrected parser.
    mode="youtube-data-api"
    same_mode=prior.get("mode")==mode and prior.get("scannerRevision")==SCANNER_REVISION
    saved={key(r):r for r in prior["records"] if r.get("youtubeVideoId") or same_mode}
    queries={k:v for k,v in prior.get("queries",{}).items() if v.get("hit") or same_mode}
    usage=prior.get("searchUsage",{}) if same_mode else {}
    progress_path=pathlib.Path(os.environ.get("YOUTUBE_PROGRESS_PATH","youtube-search-progress.json"))
    progress=json.loads(progress_path.read_text()) if progress_path.exists() else {}
    # Retry old misses once after matching changes. Keep today's quota and cooldown.
    attempted=set(progress.get("attemptedQueryHashes",[])) if progress.get("scannerRevision")==SCANNER_REVISION else set()
    if progress.get("day")==pacific_day():usage={"day":progress["day"],"calls":max(int(usage.get("calls",0)),int(progress.get("calls",0)))}
    today=pacific_day()
    used=int(usage.get("calls",0)) if usage.get("day")==today else 0
    retry_at=max(int(prior.get("providerRetryAt",0)) if same_mode else 0,int(progress.get("retryAt",0)))
    refs=collections.defaultdict(list); groups=collections.defaultdict(list)
    stats=collections.defaultdict(collections.Counter)
    samples=collections.defaultdict(list)
    for r in rows:
        if r.get("source") not in SOURCES or not r.get("id") or not r.get("url"):continue
        k=key(r);o=obs.get(k,{})
        s=stats[r["source"]];s["rows"]+=1
        m,d=missing(r,o)
        s["missingDuration"]+=m;s["missingUploadDate"]+=d
        p=pair(r)
        if p and exact_day(r):refs[p].append(r)
        if p and (r.get("durationMs") or o.get("durationMs")) and not archive(r):samples[r["source"]].append(r)
        if not (m or d):continue
        if not p or archive(r):
            s["archiveOrMissingArtistTitle"]+=1;continue
        groups[p].append((r,m,d,False))
    # Deterministic stratified controls, independent of search order and success.
    for source,rs in samples.items():
        rs.sort(key=lambda r:hashlib.sha256(repr(key(r)).encode()).hexdigest())
        for r in rs[:2]:
            p=pair(r)
            if not any(key(z[0])==key(r) for z in groups[p]):groups[p].append((r,False,False,True))
            else:
                groups[p]=[(x,m,d,c or key(x)==key(r)) for x,m,d,c in groups[p]]
    client=Client();start=time.monotonic();processed=0;matched_new=0;status="in-progress"
    def checkpoint():
        write(OUT,{"version":1,"scannerRevision":SCANNER_REVISION,"mode":mode,"records":sorted(saved.values(),key=key),"queries":queries,"providerRetryAt":retry_at,"searchUsage":{"day":today,"calls":used+client.search_calls}})
        counts=collections.defaultdict(collections.Counter)
        audit=collections.defaultdict(collections.Counter)
        for r in saved.values():
            c=counts[r["source"]];c[r["status"]]+=1
            if r.get("needsDuration") and r.get("youtubeDurationMs"):c["videoDurationFound"]+=1
            if r.get("needsUploadDate") and (r.get("youtubeUploadDay") or r.get("youtubePublishedDay")):c["videoDateFound"]+=1
            if r.get("control"):
                a=audit[r["source"]];a["sampleReviewed"]+=1
                if r.get("youtubeDurationMs"):a["sampleMatched"]+=1
                if "durationDifferenceMs" in r:a["durationWithinOneSecond"]+=abs(r["durationDifferenceMs"])<=1000
                for comp in r.get("dateComparisons",[]):
                    a["dateComparisons"]+=1;a["sameDay"]+=comp["deltaDays"]==0;a["withinSevenDays"]+=abs(comp["deltaDays"])<=7
        report={"status":status,"snapshotSha256":hashlib.sha256(args.snapshot.read_bytes()).hexdigest(),
                "inventorySha256":hashlib.sha256(args.inventory.read_bytes()).hexdigest(),"requests":client.requests,
                "uniqueQueries":len(groups),"completedQueries":sum(hashlib.sha256(json.dumps(p,ensure_ascii=False).encode()).hexdigest() in attempted or json.dumps(p,ensure_ascii=False) in queries for p in groups),
                "recordsSaved":len(saved),"sourceBaseline":stats,"results":counts,"sampleAudit":audit,
                "scannerRevision":SCANNER_REVISION,"mode":mode,"diagnostics":dict(client.diagnostics),"providerRetryAt":retry_at,"searchUsage":{"day":today,"calls":used+client.search_calls,"localLimit":DAILY_SEARCH_LIMIT},
                "mediaDownloads":0,"sourceDatesOverwritten":0,"sourceDurationsOverwritten":0,
                "policy":"Video metadata is separately labelled, not a verified measurement of source file bytes or upload day."}
        REPORT.write_text(json.dumps(report,ensure_ascii=False,indent=2,sort_keys=True)+"\n",encoding="utf-8")
        progress_path.write_text(json.dumps({"version":1,"scannerRevision":SCANNER_REVISION,"day":today,"calls":used+client.search_calls,"retryAt":retry_at,"attemptedQueryHashes":sorted(attempted)},indent=2)+"\n")
        print(json.dumps(report,ensure_ascii=False,sort_keys=True),flush=True)
    if retry_at>int(time.time()*1000):
        status="provider-cooldown";checkpoint();return
    retry_at=0
    # Sample controls first; then all duration gaps before date-only queries.
    for p,items in sorted(groups.items(),key=lambda item:(not any(x[3] for x in item[1]),not any(x[1] for x in item[1]),min(SOURCES.index(x[0]["source"]) for x in item[1]),item[0])):
        if time.monotonic()-start>=args.seconds or (args.limit and processed>=args.limit):
            status="budget-reached";break
        q=json.dumps(p,ensure_ascii=False)
        qhash=hashlib.sha256(q.encode()).hexdigest()
        is_new=q not in queries
        if is_new and qhash in attempted:continue
        if is_new:
            if used+client.search_calls>=DAILY_SEARCH_LIMIT:
                status="daily-search-budget-reached";break
            try:
                hit,reason=choose(p,client.search(p))
            except ProviderStop as e:
                status=str(e);retry_at=e.retry_at;break
            queries[q]={"hit":hit,"status":reason,"checkedAt":int(time.time()*1000)};processed+=1
            attempted.add(qhash)
            matched_new+=bool(hit)
        data=queries[q];h=data["hit"]
        for r,m,d,c in items:
            record=dict(zip(("source","id","url","revision"),key(r)),needsDuration=m,needsUploadDate=d,control=c,status=data["status"],checkedAt=data["checkedAt"])
            if h:
                record.update(youtubeVideoId=h["id"],youtubeDurationMs=h["durationMs"],youtubeUploadDay=h.get("uploadDay",""),
                              youtubePublishedDay=h.get("publishedDay",""),method=h["method"],matchingVideos=h["matchingVideos"],
                              otherVideoIds=h["otherVideoIds"],audioKind=h.get("audioKind",""),dateComparisons=compare(h,refs[p]))
                original=r.get("durationMs") or obs.get(key(r),{}).get("durationMs")
                if original:record["durationDifferenceMs"]=h["durationMs"]-original
            saved[key(r)]=record
        if is_new and processed%20==0:checkpoint()
        # A low-yield group is not a provider failure. Preserve its progress
        # and continue to other identities within the daily quota.
    else:status="complete-search-pass"
    checkpoint()
class Tests(unittest.TestCase):
    def test_audio_classification(self):
        self.assertEqual(audio_kind({"title":"Song (Official Audio)"}),"explicit-audio-label")
        self.assertEqual(audio_kind({"title":"Song","channelTitle":"Artist - Topic","description":"Provided to YouTube by Distributor\nAuto-generated by YouTube."}),"auto-generated-audio-track")
        self.assertFalse(audio_kind({"title":"Song (Official Music Video)","channelTitle":"Artist - Topic","description":"Provided to YouTube by X\nAuto-generated by YouTube."}))
        self.assertFalse(audio_kind({"title":"Song","channelTitle":"Artist"}))
    def test_canonical_dates_not_missing(self):
        for kind in ("publication","external-release","user-approved","drive-created"):
            self.assertFalse(missing({"date":1700000000000,"dateKind":kind}, {})[1])
    def test_match(self):
        self.assertTrue(match(("artist","song"),"Artist - Song (Official Audio)","other"))
        self.assertFalse(match(("artist","song"),"Artist - Song (Live)","artist"))
        self.assertFalse(match(("artist","song"),"Song","other"))
    def test_editions(self):
        p=("אמן","שיר קולולם")
        for label in ("הופעה","לייב","קולולולם","שירת המונים","Live"):
            self.assertTrue(match(p,"אמן שיר "+label,""))
        for label in ("","רמיקס","ווקאלי","הופעה בקיסריה","לייב 2025"):
            self.assertFalse(match(p,"אמן שיר "+label,""))
        self.assertFalse(match(("אמן","שיר"),"אמן שיר | Artist Song A Cappella",""))
        self.assertTrue(match(("אמן","שיר ווקאלי"),"אמן שיר אקפלה",""))
    def test_hebrew(self):
        p=pair({"artist":"אבי כהן","title":"02 אבי כהן & דוד – שיר.mp3"})
        self.assertEqual(p,("אבי כהן דוד","שיר"))
        self.assertTrue(match(p,"אבי כהן &amp; דוד - שיר | Avi and David - Song (Official Audio)",""))
        self.assertTrue(match(p,"שיר - שמע בלבד","אבי כהן דוד - Topic"))
        self.assertFalse(match(p,"אבי כהן דוד - שיר | Live",""))
        self.assertFalse(match(p,"אבי כהן דוד - שיר רמיקס",""))
    def test_api(self):
        client=Client()
        client.api="fixture"
        sn={"title":"Artist - Song | Official Audio","channelTitle":"Artist"}
        client.request_api=lambda route,params:{"items":[{"id":{"videoId":"abcdefghijk"},"snippet":sn} if route=="search" else {"id":"abcdefghijk","snippet":sn,"contentDetails":{"duration":"PT3M12S"}}]}
        self.assertEqual(client.search(("artist","song"))[0]["durationMs"],192000)
        self.assertEqual(client.search_calls,1)
    def test_dates(self):
        self.assertEqual(iso_day("2026-01-03T01:00:00Z"),"2026-01-03")
        self.assertEqual(upload_day({"date":1700000000000,"dateKind":"publication"},{}),"")
    def test_length(self):
        self.assertEqual(dur("PT3M20S"),200000)
        self.assertEqual(clock("3:20"),200000)
        self.assertEqual(dur("PT0S"),0)
    def test_ambiguous(self):
        h={"id":"abcdefghijk","title":"Artist Song","owner":"","durationMs":2000,"publishedDay":"2026-01-01"}
        self.assertEqual(choose(("artist","song"),[h,{**h,"durationMs":8000}])[1],"conflicting-audio-lengths")
    def test_archive(self):
        self.assertTrue(archive({"fileName":"bundle.7z"}))
        self.assertFalse(missing({"fileName":"bundle.rar"},{} )[0])
    def test_public_search_assignment(self):
        page='<script>var ytInitialData = {bad};</script><script>window["ytInitialData"] = {"contents":[{"videoRenderer":{"videoId":"abcdefghijk","title":{"simpleText":"Artist Song"},"lengthText":{"simpleText":"3:20"}}}]};</script>'
        self.assertEqual(parse_results(page)[0]["durationMs"],200000)
    def test_player_microformat(self):
        raw={"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"abcdefghijk","lengthSeconds":"200","title":"Artist Song","author":"Artist"},"microformat":{"playerMicroformatRenderer":{"uploadDate":"2026-01-01","publishDate":"2026-01-02"}}}
        page="<script>var ytInitialPlayerResponse = "+json.dumps(raw)+";</script>"
        result,reason=watch_metadata(page,"abcdefghijk")
        self.assertEqual(reason,"watch-verified")
        self.assertEqual(result["durationMs"],200000)
        self.assertEqual(result["uploadDay"],"2026-01-01")
        self.assertIsNone(watch_metadata(page,"zzzzzzzzzzz")[0])
    def test_duration_without_date(self):
        h={"id":"abcdefghijk","title":"Artist Song","owner":"","durationMs":2000}
        self.assertEqual(choose(("artist","song"),[h])[1],"matched-video")
    def test_retry_deadline(self):
        self.assertEqual(retry_deadline("120",1000),121000)
        self.assertEqual(retry_deadline(None,1000),86401000)
    def test_parser(self):
        p=Metas();p.feed('<meta itemprop="duration" content="PT2M"><meta itemprop="uploadDate" content="2026-01-01">')
        self.assertEqual(p.one("duration"),"PT2M")
if __name__=="__main__":
    if "--self-test" in sys.argv:unittest.main(argv=[sys.argv[0]])
    else:main()
