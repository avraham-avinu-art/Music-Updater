#!/usr/bin/env python3
"""Read-only audit. Compare the provider's two public feeds with a pinned catalog.
No audio or private Drive requests, no writes to the catalog, no retry loop."""
import collections
import gzip
import hashlib
import html.parser
import json
import pathlib
import re
import sys
import time
import urllib.parse
import urllib.request

BASE = "https://shir-bot.ze-kal.top/"
PAIRS = [(1337,1398),(1342,1343),(1383,7246),(1386,7249),(1434,70555),(1441,1442),
         (1512,1513),(1779,70257),(1780,1781),(1784,1785),(2000,70787),(2003,71279),
         (2288,2353),(2647,2658),(2648,2659),(2808,2819),(2817,2824),(2827,2838),
         (2988,4916),(3098,3100),(3099,3101),(3446,3448),(3513,3533),(3515,3531),
         (3811,70875),(4166,70790),(4252,4253),(5491,6158),(5741,5770),(5992,70882),
         (6125,6163),(6346,6624),(6350,6600),(7322,7341)]

def same_origin(url):
    u = urllib.parse.urlsplit(url)
    return u.scheme == "https" and u.hostname == "shir-bot.ze-kal.top" and u.port in (None,443) and not u.username and not u.password

class SameOrigin(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if headers.get("Retry-After"):
            raise ValueError("Provider requested a delay")
        if not same_origin(newurl):
            raise ValueError("External redirect not followed")
        return super().redirect_request(req, fp, code, msg, headers, newurl)

OPENER = urllib.request.build_opener(SameOrigin())

def get(url, limit):
    if not same_origin(url):
        raise ValueError("Unexpected source")
    time.sleep(0.8)
    req = urllib.request.Request(url, headers={"User-Agent":"Music-Updater catalog integrity audit"})
    with OPENER.open(req, timeout=25) as response:
        if response.headers.get("Retry-After"):
            raise ValueError("Provider requested a delay")
        raw = response.read(limit+1)
        if len(raw) > limit:
            raise ValueError("Response exceeds bounded audit size")
        return raw

def feed(path):
    raw = get(urllib.parse.urljoin(BASE, path),12*1024*1024)
    rows = json.loads(raw)
    if not isinstance(rows,list) or not rows or not all(isinstance(r,dict) for r in rows):
        raise ValueError("Invalid source feed")
    valid=[r for r in rows if re.fullmatch(r"[A-Za-z0-9_-]{10,200}",str(r.get("driveId",""))) and str(r.get("name","")).strip()]
    keys=collections.defaultdict(list)
    for r in valid:
        keys[str(r.get("serial",r["driveId"]))].append(r)
    return valid,keys,{"rawRows":len(rows),"validNamedDriveRows":len(valid),
                      "uniqueDriveIds":len({r["driveId"] for r in valid}),
                      "fields":sorted(set().union(*(r.keys() for r in valid))),
                      "sha256":hashlib.sha256(raw).hexdigest()}

class Scripts(html.parser.HTMLParser):
    def __init__(self):
        super().__init__();self.urls=[];self.inline=[];self.in_script=False
    def handle_starttag(self,tag,attrs):
        if tag=="script":
            src=dict(attrs).get("src")
            if src:self.urls.append(urllib.parse.urljoin(BASE,src))
            self.in_script=True
    def handle_data(self,data):
        if self.in_script:self.inline.append(data)
    def handle_endtag(self,tag):
        if tag=="script":self.in_script=False

def script_signals(name,raw):
    text=raw.decode("utf-8","replace")
    # Signals help locate frontend filtering. A keyword alone does not establish visibility.
    pattern=re.compile(r"all_songs\.json|new_songs\.json|backup|duplicat|dedup|isHidden|isBackup|hiddenSongs|עותק|גיבוי",re.I)
    signals=collections.Counter(m.group(0).lower() for m in pattern.finditer(text))
    return {"name":name,"sha256":hashlib.sha256(raw).hexdigest(),"signals":dict(signals)}

def main():
    seed_path,out=map(pathlib.Path,sys.argv[1:3])
    seed=json.loads(gzip.decompress(seed_path.read_bytes()))
    catalog=[r for r in seed["items"] if r["source"]=="bot"]
    retained={r["id"]:r for r in catalog}
    report={"basis":"pinned catalog plus live public feeds; no media access",
            "catalogRows":len(catalog),"catalogDistinctDriveIds":len({r["driveId"] for r in catalog}),
            "catalogSha256":hashlib.sha256(seed_path.read_bytes()).hexdigest()}
    try:
        all_rows,all_keys,report["allSongs"]=feed("assets/data/all_songs.json")
        new_rows,new_keys,report["newSongs"]=feed("assets/data/new_songs.json")
        live={(str(r.get("serial",r["driveId"])),str(r["driveId"])) for r in all_rows+new_rows}
        old={(str(r["id"]).removeprefix("s:"),str(r["driveId"])) for r in catalog}
        # Raw feed can contain excluded videos. Report differences, never delete.
        report["identityComparison"]={"retainedAbsentFromBothFeeds":len(old-live),
           "feedAbsentFromRetained":len(live-old),
           "retainedDriveIdsAbsentFromBothFeeds":len({d for s,d in old}-{d for s,d in live})}
        checks=[]
        for pair in PAIRS:
            members=[]
            for s in pair:
                sid=str(s);known=retained.get("s:"+sid,{})
                d=known.get("driveId")
                members.append({"serial":s,"knownArchiveMonth":bool(known.get("archiveMonthId")),
                                "allFeedExactIdentity":any(r["driveId"]==d for r in all_keys.get(sid,[])),
                                "newFeedExactIdentity":any(r["driveId"]==d for r in new_keys.get(sid,[])),
                                "rawAllFields":sorted(set().union(*(r.keys() for r in all_keys.get(sid,[])))),
                                "copyNameMarker":any(str(r.get("name","")).strip().endswith("עותק") for r in all_keys.get(sid,[]))})
            checks.append(members)
        report["pairs"]=checks
        report["pairSummary"]={"bothInAllSongs":sum(all(m["allFeedExactIdentity"] for m in p) for p in checks),
             "oneInAllSongs":sum(sum(m["allFeedExactIdentity"] for m in p)==1 for p in checks),
             "neitherInAllSongs":sum(not any(m["allFeedExactIdentity"] for m in p) for p in checks)}
        report["feedCheck"]="complete"
        parser=Scripts();parser.feed(get(BASE,6*1024*1024).decode("utf-8","replace"))
        signals=[script_signals("inline", "\n".join(parser.inline).encode("utf-8"))]
        urls=list(dict.fromkeys(u for u in parser.urls if same_origin(u)))[:10]
        for url in urls:
            signals.append(script_signals(urllib.parse.urlsplit(url).path,get(url,3*1024*1024)))
        report["frontendScriptSignals"]=signals
        report["frontendCheck"]="static script inspection; actual dynamic result visibility not established"
    except Exception as exc:
        # Stop after the first provider/network error; do not retry or evade it.
        report["stopped"]={"type":type(exc).__name__,"message":str(exc)[:300]}
    out.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps({k:v for k,v in report.items() if k!="pairs"},ensure_ascii=False,indent=2))
    if report.get("feedCheck")!="complete":sys.exit(2)

if __name__=="__main__":main()
