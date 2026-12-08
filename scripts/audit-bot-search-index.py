#!/usr/bin/env python3
"""Compare the newly observed public search index with exact feed identities.
No media, no sign-in, no fallback route after denial. Report ambiguous schemas,
not false negatives from the old DOM link format.
"""
import collections,importlib.util,json,pathlib,re,sys,unittest
ROOT=pathlib.Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location("identity",ROOT/"audit-bot-source-identity.py")
source=importlib.util.module_from_spec(spec);spec.loader.exec_module(source)

def describe(v,depth=0):
    if isinstance(v,list):
        return {"type":"list","length":len(v),"first":describe(v[0],depth+1) if v and depth<3 else None}
    if isinstance(v,dict):
        return {"type":"object","length":len(v),"fields":{str(k):describe(a,depth+1) if depth<2 else type(a).__name__ for k,a in list(v.items())[:15]}}
    return {"type":type(v).__name__}

def norm(v):
    return " ".join(str(v or "").replace("_"," ").split()).casefold()

def records(doc,js=""):
    # The public frontend explicitly declares the tuple field order:
    # data.songs.map(([serial, name, album, artist, hasPage]) => ...)
    compact=re.search(r"data\.songs\.map\(\s*\(\s*\[\s*serial\s*,\s*name\s*,\s*album\s*,\s*artist\s*,\s*hasPage\s*\]\s*\)",js)
    if compact and isinstance(doc,dict) and isinstance(doc.get("songs"),list):
        artists,albums=doc.get("artists"),doc.get("albums")
        if not isinstance(artists,list) or not isinstance(albums,list):raise ValueError("Missing public index dictionaries")
        out=[]
        for row in doc["songs"]:
            if not isinstance(row,list) or len(row) not in (4,5):raise ValueError("Invalid compact song record length")
            serial,name,album,artist=row[:4]
            if not isinstance(serial,str) or not re.fullmatch(r"\d+",serial) or not isinstance(name,str):raise ValueError("Invalid compact identity")
            if type(album) is not int or type(artist) is not int:raise ValueError("Invalid compact dictionary references")
            # Negative/out-of-range references decode to undefined in the site's JS;
            # preserve the identity, do not invent a dictionary value.
            out.append({"serial":serial,"name":name,"albumIndex":album,"artistIndex":artist,"hasPage":bool(row[4]) if len(row)==5 else False})
        if not out:raise ValueError("Empty compact song index")
        return out,"public-frontend-compact-tuples"
    if isinstance(doc,list) and doc and all(isinstance(r,dict) for r in doc):return doc,"root"
    if isinstance(doc,dict):
        # An explicitly named record list only; do not guess a compact array layout.
        lists=[(k,v) for k,v in doc.items() if k.lower() in ("songs","items","records","results","data","entries") and isinstance(v,list) and v and all(isinstance(r,dict) for r in v)]
        if len(lists)==1:return lists[0][1],lists[0][0]
    return [],"unrecognized"

def compare(doc,all_keys,new_keys,js=""):
    rows,layout=records(doc,js)
    if not rows:raise ValueError("Unrecognized or empty public search index; cannot establish membership")
    index=collections.defaultdict(list);drive_index=collections.defaultdict(list)
    serial_fields=("serial","id","songId","song_id","songSerial")
    drive_fields=("driveId","drive_id","fileId","file_id")
    for row in rows:
        for field in serial_fields:
            v=row.get(field)
            if isinstance(v,(str,int)) and re.fullmatch(r"\d+",str(v)):
                index[str(v)].append(row)
        for field in drive_fields:
            v=row.get(field)
            if isinstance(v,str) and re.fullmatch(r"[A-Za-z0-9_-]{10,200}",v):
                drive_index[v].append(row)
    report={"layout":layout,"indexSchema":describe(doc),"recordCount":len(rows),"serialKeyCount":len(index),"driveKeyCount":len(drive_index),"pairs":[]}
    # An exact named Drive ID is conclusive identity evidence; a serial alone
    # is not. Require a matching source title as corroboration without a Drive ID.
    for pair in source.PAIRS:
        members=[]
        for serial in pair:
            raw=all_keys.get(str(serial),[]) or new_keys.get(str(serial),[])
            rec={"serial":serial,"status":"unresolved"}
            if len(raw)==1:
                feed=raw[0]
                direct=drive_index.get(feed["driveId"],[])
                matches=index.get(str(serial),[])
                title=norm(feed.get("name"))
                titled=[r for r in matches if title and any(norm(r.get(k))==title for k in ("name","title","songName","song_title","songTitle"))]
                rec.update(serialCandidates=len(matches),directDriveMatches=len(direct),serialTitleMatches=len(titled))
                if len(titled)==1 and "hasPage" in titled[0]:rec["hasPage"]=titled[0]["hasPage"]
                if direct:rec["status"]="exact-drive-indexed"
                elif titled:rec["status"]="serial-title-indexed"
                elif rows:rec["status"]="not-established-in-recognized-records"
            members.append(rec)
        report["pairs"].append(members)
    positive=lambda m:m["status"] in ("exact-drive-indexed","serial-title-indexed")
    report["summary"]={"candidatePairs":len(source.PAIRS),"bothIndexed":sum(all(positive(m) for m in p) for p in report["pairs"]),
                       "oneIndexed":sum(sum(positive(m) for m in p)==1 for p in report["pairs"]),
                       "neitherEstablished":sum(not any(positive(m) for m in p) for p in report["pairs"])}
    # Exact full serial set comparison reveals whether the old feeds are
    # missing any identities indexed by the current site. No names are logged.
    feed_serials=set(all_keys)|set(new_keys)
    indexed_serials=set(index)
    report["serialSetComparison"]={"indexSerials":len(indexed_serials),"feedSerials":len(feed_serials),
        "indexOnly":sorted(indexed_serials-feed_serials),"feedOnly":sorted(feed_serials-indexed_serials),
        "ambiguousIndexedSerials":sum(len({id(r) for r in v})>1 for v in index.values())}
    report["interpretation"]="Index membership is evidence of search eligibility, not proof of rendered results or backup status. No source rows deleted."
    return report

def main():
    out=pathlib.Path(sys.argv[1])
    report={"status":"not-completed"}
    try:
        _,all_keys,_=source.feed("assets/data/all_songs.json")
        _,new_keys,_=source.feed("assets/data/new_songs.json")
        raw=source.get(source.BASE+"assets/data/search-index.json",12*1024*1024)
        js=source.get(source.BASE+"assets/js/song-search.js",3*1024*1024).decode("utf-8","replace")
        report=compare(json.loads(raw),all_keys,new_keys,js)
        pat=re.compile(r"search-index\.json|songId|driveId|serial|renderResults|searchResults|\.map\s*\(|\.filter\s*\(|/search/",re.I)
        report["frontendDataFlow"]=[{"match":m.group(),"offset":m.start(),"context":" ".join(js[max(0,m.start()-70):m.end()+100].split())} for m in list(pat.finditer(js))[:40]]
        report["status"]="index-inspected"
    except Exception as e:
        report["stopped"]={"type":type(e).__name__,"message":str(e)[:250]}
    out.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
    print(json.dumps({k:v for k,v in report.items() if k!="pairs"},ensure_ascii=False,indent=2))
    if report.get("stopped"):sys.exit(2)
class Tests(unittest.TestCase):
    def test_compact_layout(self):
        js="const songs = data.songs.map(([serial, name, album, artist, hasPage]) => ({serial,name}));"
        doc={"artists":[["A","a",2]],"albums":["B"],"songs":[["1337","Title",0,0,1],["1398","Title",0,0]]}
        rows,layout=records(doc,js)
        self.assertEqual(layout,"public-frontend-compact-tuples")
        self.assertTrue(rows[0]["hasPage"]);self.assertFalse(rows[1]["hasPage"])
        self.assertEqual(records(doc,"")[1],"unrecognized")
        with self.assertRaises(ValueError):records(dict(doc,songs=[["1337","Title",0]]),js)
if __name__=="__main__":
    if sys.argv[1]=="--self-test":unittest.main(argv=[sys.argv[0]])
    else:main()
