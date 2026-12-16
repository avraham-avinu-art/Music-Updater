#!/usr/bin/env python3
"""Resume a bounded official audio-catalog search. No media or video requests."""
import argparse, collections, datetime as dt, gzip, json, pathlib, re, runpy, time, unittest
import urllib.request, urllib.parse, urllib.error
from email.utils import parsedate_to_datetime

ROOT=pathlib.Path("reports/official-audio-metadata")
QROOT=pathlib.Path("reports/web-search-queue")
BASE=runpy.run_path(str(pathlib.Path(__file__).with_name("cross-catalog-metadata.py")))
norm,pair,key,valid_ms=(BASE[x] for x in ("norm","pair","key","valid_ms"))
PROVIDERS={"musicbrainz":1.3,"itunes":4.2}
UA="MusicUpdaterMetadata/1.0 (https://github.com/avraham-avinu-art/Music-Updater/issues)"
MAX_BODY=3*1024*1024

def day(s):
    if not isinstance(s,str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}(?:T.*)?",s):return ""
    try:
        d=dt.date.fromisoformat(s[:10])
        return d.isoformat() if dt.date(1900,1,1)<=d<=dt.date.today() else ""
    except ValueError:return ""

def needs_publication(row,cohort):
    return (row.get("source")=="bot" and row.get("dateKind")=="drive-modified"
            and bool(row.get("botIdentity")) and cohort.get(row["id"])==row["botIdentity"])

def query_url(provider,p):
    artist,title=p
    if provider=="musicbrainz":
        esc=lambda s:s.replace("\\","\\\\").replace('"','\\"')
        query='artist:"'+esc(artist)+'" AND recording:"'+esc(title)+'"'
        return "https://musicbrainz.org/ws/2/recording?"+urllib.parse.urlencode({"query":query,"fmt":"json","limit":25})
    return "https://itunes.apple.com/search?"+urllib.parse.urlencode({"term":artist+" "+title,"country":"IL","media":"music","entity":"song","limit":25,"explicit":"No"})

def extract(provider,p,data):
    out=[]
    if provider=="musicbrainz":
        for r in data.get("recordings",[]):
            credit=r.get("artist-credit",[])
            artist="".join(str(x.get("name") or x.get("artist",{}).get("name") or "")+str(x.get("joinphrase") or "") for x in credit)
            canonical="".join(str(x.get("artist",{}).get("name") or x.get("name") or "")+str(x.get("joinphrase") or "") for x in credit)
            if norm(r.get("title"))!=p[1] or p[0] not in (norm(artist),norm(canonical)):continue
            if r.get("video") is True or not re.fullmatch(r"[a-f0-9-]{36}",str(r.get("id",""))):continue
            out.append({"provider":provider,"recordingId":r["id"],"title":r.get("title"),"artist":artist,"audioDurationMs":valid_ms(r.get("length")),"audioFirstReleaseDay":day(r.get("first-release-date")),"url":"https://musicbrainz.org/recording/"+r["id"]})
    else:
        for r in data.get("results",[]):
            if r.get("wrapperType")!="track" or r.get("kind")!="song" or r.get("trackExplicitness")=="explicit":continue
            if (norm(r.get("artistName")),norm(r.get("trackName")))!=p:continue
            if type(r.get("trackId")) is not int:continue
            out.append({"provider":provider,"trackId":r["trackId"],"title":r.get("trackName"),"artist":r.get("artistName"),"album":r.get("collectionName"),"audioDurationMs":valid_ms(r.get("trackTimeMillis")),"audioEditionReleaseDay":day(r.get("releaseDate")),"url":"https://itunes.apple.com/lookup?id="+str(r["trackId"])})
    return out

class Stop(Exception):
    def __init__(self,reason,retry):
        self.retry=retry;super().__init__(reason)

def deadline(header):
    now=int(time.time())
    try:return now+max(60,int(header))
    except (TypeError,ValueError):pass
    try:return max(now+60,int(parsedate_to_datetime(header).timestamp()))
    except (TypeError,ValueError,OverflowError):return now+86400

def get_json(provider,url):
    request=urllib.request.Request(url,headers={"User-Agent":UA,"Accept":"application/json"})
    try:
        with urllib.request.urlopen(request,timeout=18) as response:
            final=urllib.parse.urlsplit(response.geturl())
            if final.scheme!="https" or final.hostname not in {"musicbrainz.org","itunes.apple.com"}:raise Stop("unexpected-redirect",deadline(None))
            raw=response.read(MAX_BODY+1)
            if len(raw)>MAX_BODY:raise Stop("oversize-response",deadline(None))
            data=json.loads(raw)
            if not isinstance(data,dict) or not isinstance(data.get("recordings" if provider=="musicbrainz" else "results"),list):raise Stop("unexpected-response",deadline(None))
            return data
    except urllib.error.HTTPError as e:
        raise Stop("http-"+str(e.code),deadline(e.headers.get("Retry-After"))) from e
    except (urllib.error.URLError,TimeoutError,ValueError,OSError) as e:
        raise Stop("connection-or-json-error",int(time.time())+3600) from e

def load_state():
    f=ROOT/"state.json.gz"
    return json.loads(gzip.decompress(f.read_bytes())) if f.exists() else {"version":1,"queries":{},"cooldown":{}}

def save(state,groups,status,calls):
    ROOT.mkdir(parents=True,exist_ok=True)
    f=ROOT/"state.json.gz";tmp=f.with_suffix(".tmp")
    tmp.write_bytes(gzip.compress(json.dumps(state,ensure_ascii=False,separators=(",",":")).encode(),mtime=0));tmp.replace(f)
    stats=collections.defaultdict(collections.Counter);parts=[];records=[]
    for p,rows in groups.items():
        q=json.dumps(p,ensure_ascii=False)
        attempts=state["queries"].get(q,{})
        if not attempts:continue
        hits=[h for attempt in attempts.values() for h in attempt.get("matches",[])]
        ds=sorted({h["audioDurationMs"] for h in hits if h.get("audioDurationMs")})
        dates=sorted({d for h in hits for d in (h.get("audioFirstReleaseDay"),h.get("audioEditionReleaseDay")) if d})
        for r in rows:
            c=stats[r["source"]];c["attempted"]+=1;c["bothProvidersAttempted"]+=len(attempts)==len(PROVIDERS)
            if hits:c["matchedAudioEdition"]+=1
            if r.get("needsAudioDuration") and ds:
                if (ds[-1]+500)//1000-(ds[0]+500)//1000<=5:c["consistentAudioDurationCandidate"]+=1
                else:c["durationConflict"]+=1
            if r.get("needsExactCatalogDay") and dates:
                if len(dates)==1:c["consistentReleaseDayCandidate"]+=1
                else:c["releaseDayConflict"]+=1
            if not hits:continue
            x={f:r.get(f,"") for f in ("source","id","url","revision","artist","title")}
            x.update(needsAudioDuration=r.get("needsAudioDuration"),needsExactCatalogDay=r.get("needsExactCatalogDay"),matches=hits,
                     durationValuesMs=ds,releaseDays=dates,originalFileMeasured=False,originalUploadDayVerified=False)
            if r.get("needsAudioDuration") and ds and (ds[-1]+500)//1000-(ds[0]+500)//1000<=5:x["candidateAudioDurationMs"]=ds[0]
            if r.get("needsExactCatalogDay") and len(dates)==1:x["candidateAudioReleaseDay"]=dates[0]
            records.append(x)
    for old in ROOT.glob("matches-*.json"):old.unlink()
    for i in range(0,len(records),100):
        f=ROOT/f"matches-{i//100+1:04d}.json"
        f.write_text(json.dumps(records[i:i+100],ensure_ascii=False,separators=(",",":"))+"\n",encoding="utf-8")
        parts.append({"file":f.name,"rows":len(records[i:i+100])})
    report={"status":status,"uniqueEligibleQueries":len(groups),"queryProviderAttempts":sum(len(x) for x in state["queries"].values()),"callsThisRun":calls,
            "counts":stats,"providerCooldown":state["cooldown"],"recordsWithMatches":len(records),"parts":parts,
            "policy":"Exact artist and title, audio recordings only. Edition durations and release days are not proof of original file identity or upload day. No source database fields changed."}
    (ROOT/"report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps({k:v for k,v in report.items() if k!="parts"},ensure_ascii=False),flush=True)

def main():
    ap=argparse.ArgumentParser();ap.add_argument("--limit",type=int,default=120);ap.add_argument("--seconds",type=int,default=900)
    ap.add_argument("--catalog",type=pathlib.Path);ap.add_argument("--inventory",type=pathlib.Path)
    a=ap.parse_args()
    groups=collections.defaultdict(list)
    if a.catalog and a.inventory:
        resolver=runpy.run_path(str(pathlib.Path(__file__).with_name("resolve-canonical-metadata.py")))
        doc=resolver["read"](a.catalog);inventory=resolver["read"](a.inventory)
        corrections=pathlib.Path("reports/verified-source-format-corrections.json")
        if corrections.is_file():
            resolver["apply_source_formats"](doc["items"],inventory,resolver["read"](corrections)["records"])
        cohort=resolver["read"](pathlib.Path("reports/shirbot-may-cohort.json"))
        observations={key(x):x for x in inventory["observations"]}
        for r in doc["items"]:
            if r.get("source") not in BASE["SOURCES"] or BASE["archive"](r):continue
            observed=observations.get(key(r),{})
            needs_audio=not (valid_ms(r.get("durationMs")) or valid_ms(observed.get("durationMs")))
            needs_date=not resolver["exact"](r) or needs_publication(r,cohort)
            if not(needs_audio or needs_date):continue
            p=pair(r)
            if p:groups[p].append(dict(r,needsAudioDuration=needs_audio,needsExactCatalogDay=needs_date))
    else:
        manifest=json.loads((QROOT/"manifest.json").read_text())
        pending_path=pathlib.Path("reports/canonical-metadata/pending.json")
        pending={key(r):r for r in json.loads(pending_path.read_text())} if pending_path.is_file() else None
        for part in manifest["parts"]:
            for r in json.loads((QROOT/part["file"]).read_text()):
                if pending is not None:
                    item=pending.get(key(r))
                    if item is None:continue
                    r=dict(r,needsAudioDuration=bool(item.get("durationPending")),needsExactCatalogDay=bool(item.get("datePending")))
                if r.get("archive") or not (r.get("needsAudioDuration") or r.get("needsExactCatalogDay")):continue
                p=pair(r)
                if p:groups[p].append(r)
    state=load_state();calls=collections.Counter();status={};start=time.monotonic()
    order=sorted(groups,key=lambda p:(not any(r["needsAudioDuration"] for r in groups[p]),min(("news","nigun","shmil","bot").index(r["source"]) for r in groups[p]),p))
    for provider,delay in PROVIDERS.items():
        if state["cooldown"].get(provider,{}).get("until",0)>time.time():
            status[provider]="provider-cooldown";continue
        state["cooldown"].pop(provider,None);last=0
        status[provider]="complete-pass"
        for p in order:
            q=json.dumps(p,ensure_ascii=False)
            if provider in state["queries"].get(q,{}):continue
            if calls[provider]>=a.limit or time.monotonic()-start>=a.seconds:
                status[provider]="batch-limit";break
            time.sleep(max(0,delay-(time.monotonic()-last)));last=time.monotonic()
            url=query_url(provider,p);calls[provider]+=1
            try:data=get_json(provider,url)
            except Stop as e:
                status[provider]=str(e);state["cooldown"][provider]={"until":e.retry,"reason":str(e)};break
            matches=extract(provider,p,data)
            state["queries"].setdefault(q,{})[provider]={"checkedAt":int(time.time()),"queryUrl":url,"matches":matches}
            if calls[provider]%20==0:save(state,groups,status,calls)
        save(state,groups,status,calls)
    save(state,groups,status,calls)

class Tests(unittest.TestCase):
    def test_batch_identity(self):
        row=dict(source="bot",id="s:1",botIdentity="original",dateKind="drive-modified")
        cohort={"s:1":"original"}
        self.assertTrue(needs_publication(row,cohort))
        self.assertFalse(needs_publication(dict(row,botIdentity="new"),cohort))
        self.assertFalse(needs_publication(dict(row,dateKind="external-release"),cohort))
        self.assertFalse(needs_publication(dict(row,id="s:2"),cohort))
    def test_itunes_video_exclusion(self):
        r={"wrapperType":"track","kind":"music-video","artistName":"Artist","trackName":"Song","trackId":1,"trackTimeMillis":123000}
        self.assertFalse(extract("itunes",("artist","song"),{"results":[r]}))
        r["kind"]="song"
        self.assertEqual(extract("itunes",("artist","song"),{"results":[r]})[0]["audioDurationMs"],123000)
    def test_wrong_version(self):
        r={"wrapperType":"track","kind":"song","artistName":"Artist","trackName":"Song Live","trackId":1,"trackTimeMillis":123000}
        self.assertFalse(extract("itunes",("artist","song"),{"results":[r]}))
    def test_mb(self):
        r={"id":"00000000-0000-0000-0000-000000000000","title":"Song","artist-credit":[{"name":"Artist","artist":{"name":"Artist"}}],"length":123000,"first-release-date":"2020-01-02"}
        self.assertEqual(extract("musicbrainz",("artist","song"),{"recordings":[r]})[0]["audioFirstReleaseDay"],"2020-01-02")
        r["video"]=True
        self.assertFalse(extract("musicbrainz",("artist","song"),{"recordings":[r]}))
    def test_day(self):
        self.assertFalse(day("2020"));self.assertFalse(day("2020-02-30"))
        self.assertEqual(day("2020-01-02T00:00:00Z"),"2020-01-02")

if __name__=="__main__":
    import sys
    if "--self-test" in sys.argv:unittest.main(argv=[sys.argv[0]])
    else:main()
