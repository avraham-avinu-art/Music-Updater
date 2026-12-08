#!/usr/bin/env python3
"""Use source cards, not media downloads, to fill known missing public fields."""
import argparse, collections, gzip, json, pathlib, re, sqlite3, tempfile, time, unittest
import unicodedata
from urllib.parse import urljoin, urlsplit, parse_qs, unquote, urlencode
from urllib.request import Request, build_opener, HTTPRedirectHandler
from urllib.error import HTTPError
from bs4 import BeautifulSoup

ROOT=pathlib.Path("catalog-seed")
EXT=(".zip",".rar",".7z",".tar",".gz",".tgz",".bz2",".tbz",".tbz2",".xz",".txz",".zst",".tzst",".cab",".arj",".lzma",".lz4",".z")
MIME={".zip":"application/zip",".rar":"application/vnd.rar",".7z":"application/x-7z-compressed",".gz":"application/gzip",".tar":"application/x-tar"}
SIZE=re.compile(r"(?i)([0-9]+(?:[.,][0-9]+)?)\s*(GB|MB|KB|ג\s*[\"״']?\s*[בג]|מ\s*[\"״']?\s*ב|ק\s*[\"״']?\s*ב)(?![A-Za-z])")
DURATION=re.compile(r"(?:⏱(?:️)?|(?:משך(?: השמע)?|אורך)\s*[:：])\s*(\d{1,2}:\d{2}(?::\d{2})?)")
NIGUN="https://nigun.pages.dev/"
NEWS="https://newsmusic.blogspot.com/"
NEWS_PAGES=[NEWS+"search/label/GADEIL",NEWS+"2023/09/blog-post_96.html"]
SHMIL="https://music.newsupdates.click/"
def key(r):return (r.get("source"),r.get("id"),r.get("url"),r.get("revision",""))
def norm(s):
    return " ".join("".join(c if c.isalnum() else " " for c in unicodedata.normalize("NFKD",str(s)).lower() if not unicodedata.category(c).startswith("M")).split())
def size_label(s):
    m=SIZE.search(s or "")
    if not m:return 0
    unit=m[2].lower()[0]; factor={"g":1024**3,"ג":1024**3,"m":1024**2,"מ":1024**2,"k":1024,"ק":1024}[unit]
    return round(float(m[1].replace(",","."))*factor)
def duration(s):
    try:
        parts=[int(v) for v in s.split(":")]
        if len(parts) not in (2,3) or any(v<0 for v in parts) or any(v>=60 for v in parts[1:]):return 0
        n=0
        for v in parts:n=n*60+v
        return n*1000 if 0<n<=86400 else 0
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
    ids.update(b.get("data-pid","") for b in card.select("[data-pid]"))
    if row["id"]!="n:"+next(iter(ids-{""}),"") or len(ids-{""})!=1:return {}
    # Same card and same advertised media URL; do not borrow clip length.
    links={urljoin(NIGUN,a.get("href","")) for a in card.select("a[href]")}
    if row["url"] not in links:return {}
    found=set()
    for el in [card]+card.select("[data-duration-ms],[data-duration-seconds],[data-duration],.track-duration,[itemprop=duration]"):
        ms=el.get("data-duration-ms","")
        if ms.isdigit() and 0<int(ms)<=86400000:found.add(int(ms))
        sec=el.get("data-duration-seconds","")
        try:
            if 0<float(sec)<=86400:found.add(round(float(sec)*1000))
        except ValueError:pass
        v=duration(el.get("data-duration",""))
        if v:found.add(v)
        if el.get("itemprop")=="duration" or "track-duration" in el.get("class",[]):
            v=duration(el.get("content",el.get_text(" ",strip=True)))
            if v:found.add(v)
    for m in DURATION.finditer(card.get_text(" ",strip=True)):
        v=duration(m[1])
        if v:found.add(v)
    # Prefer an explicit unique result. A visible seconds-rounded value and
    # a machine duration may differ by less than a second.
    out={}
    if found and max(found)-min(found)<1000:out["durationMs"]=max(found)
    text=card.get_text(" ",strip=True)
    if len(set(m[0] for m in SIZE.finditer(text)))==1:
        n=size_label(text)
        if n:out["sizeEstimate"]=n
    return out
def news_fields(post,row):
    fid=row.get("driveId") or driveid(row["url"])
    if not fid:return {}
    links=[(urljoin(NEWS,a.get("href","")),a.get_text(" ",strip=True)) for a in post.select("a[href]")]
    matching=[label for url,label in links if driveid(url)==fid]
    if not matching:return {}
    body=post.get_text(" ",strip=True)
    alts=sorted({url for url,label in links if archive(url)})
    # Exactly one alternate archive in the same post and an explicit archive
    # description. Never reinterpret a separate audio track as the album.
    if len(alts)!=1 or not (any(re.search(r"(?i)zip|זיפ|דחוס",t) for t in matching) or re.search(r"(?i)(?:קובץ|גודל)\s+(?:קובץ\s+)?(?:זיפ|zip)",body)):return {}
    link=alts[0]
    filename=unquote(urlsplit(link).path.rsplit("/",1)[-1])
    ext=next((e for e in EXT if filename.lower().endswith(e)),"")
    result={"mime":MIME.get(ext,"application/octet-stream"),"fileName":filename,"durationMs":0,"alternateDownloadUrl":link}
    # The original and alternate may have different bytes; the displayed
    # album size belongs to the album label, not verified exact bytes.
    matches=list(SIZE.finditer(body))
    if len({m[0] for m in matches})==1:
        n=size_label(body)
        if n:result["sizeEstimate"]=n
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
def run(snapshot,inventory,history,report,allow_live=True,pauses=None):
    doc=json.loads(snapshot.read_text())
    old=json.loads(gzip.decompress(inventory.read_bytes()))
    known={key(r):r for r in old["observations"]}
    rows=doc["items"]
    counts=collections.defaultdict(collections.Counter)
    missing=collections.defaultdict(list)
    for r in rows:
        source=r["source"];o=known.get(key(r),{})
        if source not in ("news","nigun","shmil"):continue
        c=counts[source];c["rows"]+=1
        if not (r.get("durationMs") or o.get("durationMs")) or not (r.get("size") or o.get("size")):missing[source].append(r)
    nindex={r["id"]:r for r in missing["nigun"]}
    dindex={r.get("driveId") or driveid(r["url"]):r for r in missing["news"] if r.get("driveId") or driveid(r["url"])}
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
                    if r:apply(r,nigun_fields(card,r),counts[source])
            else:
                for a in card.select("a[href]"):
                    fid=driveid(urljoin(NEWS,a.get("href","")))
                    r=dindex.get(fid)
                    if r:apply(r,news_fields(card,r),counts[source])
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
                    elif any(fid in payload for fid in dindex):process(payload,source)
    if allow_live:
        for url in NEWS_PAGES:
            try:process(get(url),"news");counts["news"]["publicPages"]+=1
            except (OSError,ValueError) as e:
                counts["news"]["pageUnavailable"]+=1
                if isinstance(e,HTTPError) and e.code in (401,403,429):break
        # Public HTML only, and no retry while the same provider is on cooldown.
        if int((pauses or {}).get("nigun",0))<=int(time.time()*1000):
            for r in missing["nigun"]:
                if r.get("durationMs") or known.get(key(r),{}).get("durationMs"):continue
                try:
                    q=urlencode({"sort":"new","f":"mp3","offset":0,"limit":40,"q":r.get("title","")})
                    payload=json.loads(get(NIGUN+"api/songs?"+q))
                    process(payload["html"],"nigun");counts["nigun"]["publicPages"]+=1
                    time.sleep(.5)
                except (OSError,ValueError,KeyError) as e:
                    counts["nigun"]["pageUnavailable"]+=1
                    if isinstance(e,HTTPError) and (e.code in (401,403,429) or e.headers.get("Retry-After")):break
        else:counts["nigun"]["liveCooldown"]=1
        try:
            page=get(SHMIL)
            m=re.search(r"(?m)^[\t ]*(?:let|const|var)\s+songsData\s*=\s*(?=\[)",page)
            if m:
                raw,_=json.JSONDecoder().raw_decode(page[m.end():])
                for r in raw:shmil(r)
                counts["shmil"]["publicPages"]+=1
        except (OSError,ValueError):counts["shmil"]["pageUnavailable"]+=1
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
            archive_row=bool(r.get("alternateDownloadUrl")) or r.get("fileName","").lower().endswith(EXT)
            if archive_row:c["durationNotApplicable"]+=1
            elif not (r.get("durationMs") or o.get("durationMs")):c["missingDuration"]+=1
            if r.get("size") or o.get("size"):c["exactSizeKnown"]+=1
            elif r.get("sizeEstimate"):c["publishedSizeKnown"]+=1
            else:c["missingAnySize"]+=1
    snapshot.write_text(json.dumps(doc,ensure_ascii=False,separators=(",",":")),encoding="utf-8")
    out={"sources":counts,"duplicateCandidates":candidates,"mediaDownloads":0,"checkedAt":int(time.time()*1000)}
    report.write_text(json.dumps(out,ensure_ascii=False,indent=2),encoding="utf-8")
    print(json.dumps({"sources":counts,"mediaDownloads":0},ensure_ascii=False))
class Tests(unittest.TestCase):
    def test_nigun_visible_duration(self):
        row={"id":"n:123","url":NIGUN+"d/song.mp3"}
        card=cards('<article class="song" data-pid="123"><a href="/d/song.mp3">Download</a><span>⏱ 4:34 · 10.5MB</span></article>',"nigun")[0]
        self.assertEqual(nigun_fields(card,row),{"durationMs":274000,"sizeEstimate":11010048})
        self.assertFalse(nigun_fields(card,dict(row,id="n:456")))
    def test_news_album(self):
        row={"url":"https://drive.google.com/file/d/abcdefghij/view"}
        post=cards('<div class="post-outer">גודל קובץ זיפ: 72 מ"ב <a href="https://drive.google.com/file/d/abcdefghij/view">ZIP</a><a href="https://archive.org/download/test/album.zip">Download</a></div>',"news")[0]
        self.assertEqual(news_fields(post,row)["sizeEstimate"],72*1024**2)
        self.assertEqual(news_fields(post,row)["alternateDownloadUrl"],"https://archive.org/download/test/album.zip")
    def test_size(self):
        self.assertEqual(size_label("גודל הקובץ: 7.3 MB"),7654605)
if __name__=="__main__":
    if "--self-test" in __import__("sys").argv:unittest.main(argv=["test"])
    else:
        p=argparse.ArgumentParser();p.add_argument("--snapshot",type=pathlib.Path,required=True);p.add_argument("--inventory",type=pathlib.Path,required=True);p.add_argument("--report",type=pathlib.Path,required=True);p.add_argument("--local-only",action="store_true");p.add_argument("--pauses",default="{}");a=p.parse_args()
        run(a.snapshot,a.inventory,ROOT/"history-index-20261203.db.gz",a.report,not a.local_only,json.loads(a.pauses))
