#!/usr/bin/env python3
"""Read-only audit. Absence never follows from an incomplete page or search.
No media downloads, no writes to either catalog branch."""
import collections, datetime, gzip, json, pathlib, re, sys, time, unittest
from urllib.parse import urlparse, urljoin, urlencode, parse_qs
from urllib.request import urlopen, Request
from urllib.error import HTTPError
from zoneinfo import ZoneInfo
from bs4 import BeautifulSoup

BASE="https://nigun.pages.dev"
ID=re.compile(r"^/song/([A-Za-z0-9_-]+)/*$")
COUNT=re.compile(r"ארכיון מלא של\s*([\d,]+)\s+.*?עמוד\s+(\d+)\s+מתוך\s+(\d+)")
ZONE=ZoneInfo("Asia/Jerusalem")
calls=0
def get(path):
    global calls
    url=urljoin(BASE,path)
    if urlparse(url).scheme!="https" or urlparse(url).netloc!="nigun.pages.dev":
        raise ValueError("Nonpublic or foreign URL")
    if calls:time.sleep(.65)
    calls+=1
    with urlopen(Request(url,headers={"User-Agent":"Mozilla/5.0 (compatible; CatalogPublicAudit/1.0)","Accept":"text/html,application/json","Cache-Control":"no-cache"}),timeout=18) as res:
        if urlparse(res.geturl()).netloc!="nigun.pages.dev":raise ValueError("Unexpected redirect")
        raw=res.read(8_000_001)
        if len(raw)>8_000_000:raise ValueError("Oversized response")
        return raw.decode("utf-8")
def archive_page(raw):
    soup=BeautifulSoup(raw,"html.parser")
    count=COUNT.search(" ".join(soup.stripped_strings))
    if not count:raise ValueError("Public archive total/page marker not found")
    total,page,pages=(int(x.replace(",","")) for x in count.groups())
    rows={}
    for a in soup.select("a[href]"):
        u=urlparse(urljoin(BASE,a["href"]))
        m=ID.fullmatch(u.path)
        if m and u.netloc=="nigun.pages.dev":
            title=a.get_text(" ",strip=True)
            if title:rows[m.group(1)]=title
    if not rows:raise ValueError("No public song links")
    next_url=None
    for a in soup.select("a[href]"):
        u=urlparse(urljoin(BASE,a["href"]))
        q=parse_qs(u.query)
        if u.netloc=="nigun.pages.dev" and u.path=="/songs" and q.get("page")==[str(page+1)]:
            next_url=u.geturl();break
    return total,page,pages,rows,next_url
def inventory():
    total=pages=None;seen={};url=BASE+"/songs"
    for i in range(1,101):
        n,p,k,rows,next_url=archive_page(get(url))
        if total is None:total,pages=n,k
        if (n,p,k)!=(total,i,pages):raise ValueError("Archive total or page number changed during enumeration")
        if seen.keys()&rows.keys():raise ValueError("Duplicate IDs across public archive pages")
        seen.update(rows)
        print("Public archive page",i,"/",pages,"cumulative",len(seen),flush=True)
        if i==pages:
            if len(seen)!=total:raise ValueError(f"Archive inventory mismatch: {len(seen)}/{total}")
            return seen,{"declaredRows":total,"pages":pages,"complete":True}
        url=next_url or BASE+"/songs?"+urlencode({"page":i+1})
    raise ValueError("Archive exceeds safety limit")

def visible_audio(day):
    ids={};offset=0
    for page in range(25):
        params={"sort":"new","f":"mp3","offset":offset,"limit":40,"from":day,"to":day}
        payload=json.loads(get("/api/songs?"+urlencode(params)))
        soup=BeautifulSoup(payload["html"],"html.parser");cards=soup.select("article.song")
        n=payload["count"]
        if type(n)!=int or not 0<=n<=40 or n!=len(cards) or type(payload["done"])!=bool:raise ValueError("Invalid audio page")
        for c in cards:
            pid=c.get("data-pid","")
            if not pid or pid in ids:raise ValueError("Invalid or repeated audio card")
            button=c.select_one("button.pp[data-pid]")
            ids[pid]={"title":button.get("data-title","") if button else c.get("data-title",""),
                      "artist":c.get("data-artist",""),"hasAudioDownload":any(
                        re.search(r"\.(?:mp3|m4a|aac|flac|ogg|opus|wav)(?:$|\?)",a.get("href",""),re.I)
                        for a in c.select("a[href]"))}
        if payload["done"]:return ids
        if not n:raise ValueError("Nonterminal empty audio page")
        offset+=n
    raise ValueError("Audio listing did not reach its terminal page")

def summary_row(r):
    return {k:r.get(k,"") for k in ("id","title","artist","date","url","fileName","durationMs","size")}
def audit(path,output):
    output.mkdir(exist_ok=True,parents=True)
    rows=[r for r in json.loads(gzip.decompress(path.read_bytes()))["items"] if r["source"]=="nigun"]
    catalog={r["id"].removeprefix("n:"):r for r in rows}
    if len(catalog)!=len(rows):raise ValueError("Duplicate catalog identity")
    result={"catalogRows":len(rows),"checkedAt":int(time.time()*1000),"complete":False,"missing":[],"artistMissing":[],"clipOrUnavailableCandidates":[]}
    try:
        public,info=inventory()
        result.update(info)
        result["presentInPublicArchive"]=len(catalog.keys()&public.keys())
        result["publicOnlyCount"]=len(public.keys()-catalog.keys())
        result["missing"]=[summary_row(catalog[k]) for k in sorted(catalog.keys()-public.keys())]
        (output/"public-ids.json").write_text(json.dumps(public,ensure_ascii=False,sort_keys=True))
        candidates=[r for r in rows if not r.get("artist","").strip()]
        days={}
        for r in candidates:
            row=summary_row(r);pid=r["id"].removeprefix("n:")
            row["inPublicArchive"]=pid in public;row["publicTitle"]=public.get(pid,"")
            if r.get("date"):
                day=datetime.datetime.fromtimestamp(r["date"]/1000,ZONE).date().isoformat()
                if day not in days:
                    try:days[day]=visible_audio(day)
                    except HTTPError as e:
                        days[day]=None
                        result["audioError"]=f"HTTP {e.code}"
                        if e.code in (401,403,429,503) or e.headers.get("Retry-After"):
                            result["audioCheckPaused"]=True
                    except Exception as e:
                        days[day]=None;result["audioError"]=str(e)
                day_cards=days.get(day)
                row["inAudioListing"]=None if day_cards is None else pid in day_cards
                row["audioCard"]=day_cards.get(pid,{}) if day_cards else {}
            result["artistMissing"].append(row)
            if row.get("inAudioListing") is False:result["clipOrUnavailableCandidates"].append(row)
            if result.get("audioCheckPaused"):break
    except Exception as e:
        result["error"]=f"{type(e).__name__}: {e}"
    finally:
        result["requests"]=calls
        (output/"report.json").write_text(json.dumps(result,ensure_ascii=False,indent=2))
        print(json.dumps({k:v for k,v in result.items() if k not in ("missing","artistMissing","clipOrUnavailableCandidates")},ensure_ascii=False))
        print("PUBLIC MISSING",json.dumps(result["missing"],ensure_ascii=False))
        print("MISSING ARTIST",json.dumps(result["artistMissing"],ensure_ascii=False))
    if not result["complete"]:raise SystemExit("Incomplete inventory; no negative membership conclusions")

class Tests(unittest.TestCase):
    def test_page(self):
        n,i,p,rows,next_url=archive_page('<main>ארכיון מלא של 3 סינגלים וקליפים. עמוד 1 מתוך 2.<a href="/song/abc">One</a><a href="/song/def">Two</a><a href="/songs?page=2">2</a></main>')
        self.assertEqual((n,i,p),(3,1,2))
        self.assertEqual(rows,{"abc":"One","def":"Two"})
        self.assertEqual(next_url,BASE+"/songs?page=2")
    def test_incomplete(self):
        with self.assertRaises(ValueError):archive_page('<a href="/song/a">One</a>')

if __name__=="__main__":
    if "--self-test" in sys.argv:unittest.main(argv=[sys.argv[0]])
    else:audit(pathlib.Path(sys.argv[1]),pathlib.Path(sys.argv[2]))
