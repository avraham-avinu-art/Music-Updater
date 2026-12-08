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

def records(doc):
    if isinstance(doc,list) and doc and all(isinstance(r,dict) for r in doc):return doc,"root"
    if isinstance(doc,dict):
        # An explicitly named record list only; do not guess a compact array layout.
        lists=[(k,v) for k,v in doc.items() if k.lower() in ("songs","items","records","results","data","entries") and isinstance(v,list) and v and all(isinstance(r,dict) for r in v)]
        if len(lists)==1:return lists[0][1],lists[0][0]
    return [],"unrecognized"

def compare(doc,all_keys,new_keys):
    rows,layout=records(doc)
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
                if direct:rec["status"]="exact-drive-indexed"
                elif titled:rec["status"]="serial-title-indexed"
                elif rows:rec["status"]="not-established-in-recognized-records"
            members.append(rec)
        report["pairs"].append(members)
    positive=lambda m:m["status"] in ("exact-drive-indexed","serial-title-indexed")
    report["summary"]={"candidatePairs":len(source.PAIRS),"bothIndexed":sum(all(positive(m) for m in p) for p in report["pairs"]),
                       "oneIndexed":sum(sum(positive(m) for m in p)==1 for p in report["pairs"]),
                       "neitherEstablished":sum(not any(positive(m) for m in p) for p in report["pairs"])}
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
        report=compare(json.loads(raw),all_keys,new_keys)
        pat=re.compile(r"search-index\.json|songId|driveId|serial|renderResults|searchResults|\.map\s*\(|\.filter\s*\(|/search/",re.I)
        report["frontendDataFlow"]=[{"match":m.group(),"offset":m.start(),"context":" ".join(js[max(0,m.start()-70):m.end()+100].split())} for m in list(pat.finditer(js))[:40]]
        report["status"]="index-inspected"
    except Exception as e:
        report["stopped"]={"type":type(e).__name__,"message":str(e)[:250]}
    out.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
    print(json.dumps({k:v for k,v in report.items() if k!="pairs"},ensure_ascii=False,indent=2))
    if report.get("stopped"):sys.exit(2)
if __name__=="__main__":main()
