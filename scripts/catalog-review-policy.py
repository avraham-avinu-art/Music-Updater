#!/usr/bin/env python3
"""One reviewed manifest supplies both host loss checks and device data resources."""
import argparse,json,pathlib,gzip
ROOT=pathlib.Path(__file__).resolve().parents[1]
MANIFEST=ROOT/"catalog-seed/reviewed-catalog-cleanup.json"
RULES=json.loads(MANIFEST.read_text(encoding="utf-8"))
if RULES.get("version")!=1:raise ValueError("Unknown reviewed catalog policy")
EXCLUDED={(r["source"],r["id"]) for r in RULES["excluded"]}
BOT_DRIVES={r["driveId"] for r in RULES["excluded"] if r["source"]=="bot"}
with gzip.open(ROOT/"catalog-seed/shirbot-identities.json.gz") as stream:
    BINDINGS=json.load(stream)
PLACEHOLDER_TITLES={r["id"]:r["title"] for r in RULES["excluded"] if r["source"]=="bot" and r.get("title")}
def excluded(row):
    # Unresolved archive rows can return with a new page revision and no Drive binding.
    title=PLACEHOLDER_TITLES.get(row.get("id"))
    if (title and row.get("source")=="bot" and not row.get("botIdentity")
            and (row.get("botArchiveKey") or row.get("driveId"))=="shirbot_row_"+row["id"][2:]
            and title in (row.get("title"),row.get("sourceTitle"))):return True
    binding=BINDINGS.get(row.get("id"))
    if row.get("source")=="bot" and binding and binding[0] in BOT_DRIVES:
        if row.get("botIdentity")==binding[1] or row.get("driveId")==binding[1]:return True
        if row.get("botRevision")==binding[2] and (row.get("botArchiveKey") or row.get("driveId"))=="shirbot_row_"+row["id"][2:]:return True
    return ((row.get("source")=="bot" and row.get("driveId") in BOT_DRIVES)
            or (row.get("source")!="bot" and (row.get("source"),row.get("id")) in EXCLUDED))
def unauthorized_loss(old,new):
    new_ids={(r["source"],r["id"]) for r in new["items"]}
    return {(r["source"],r["id"]) for r in old["items"]
            if (r["source"],r["id"]) not in new_ids and not excluded(r)}
def learned_spellings(rows, reserved):
    """Learn only unambiguous Hebrew full names corroborated on distinct tracks."""
    import re, collections, itertools, unicodedata
    def normalize(value):
        value=unicodedata.normalize("NFKD",value or "")
        value=re.sub("[\u0591-\u05bd׳״'’\"]","",value)
        return " ".join(value.split())
    def shape(text):
        return re.sub("(?<=[א-ת])[אעוי](?=[א-ת])","",text)
    known={normalize(v) for group in reserved for v in group}
    buckets=collections.defaultdict(list)
    counts=collections.Counter()
    for row in rows:
        if excluded(row):continue
        artist=normalize(row.get("artist"))
        title=normalize(row.get("title"))
        duration=row.get("durationMs") or 0
        if not re.fullmatch("[א-ת]{2,16} [א-ת]{2,20}",artist) or duration<60000:continue
        if artist.startswith(("מקהלת ","תזמורת ","ישיבת ","להקת ","הרב ")):continue
        if len(title)<4 or len(shape(artist))<6:continue
        counts[artist]+=1
        buckets[shape(artist),title].append((artist,row["source"],duration,row.get("size") or 0))
    votes=collections.defaultdict(set)
    for (_,title),entries in buckets.items():
        if len(entries)>30:continue
        for (a,sa,da,za),(b,sb,db,zb) in itertools.combinations(entries,2):
            if a==b or sa==sb or abs(da-db)>1000:continue
            if abs(da-db)>150 and not (za and za==zb):continue
            votes[tuple(sorted((a,b)))].add(title)
    aliases=collections.defaultdict(set)
    for (a,b),titles in votes.items():
        if len(titles)>=2:
            aliases[a].add(b)
            aliases[b].add(a)
    for a in sorted(aliases):
        if len(aliases[a])!=1:continue
        b=next(iter(aliases[a]))
        if a<b and len(aliases[b])==1 and not known.intersection((a,b)):
            yield sorted((a,b),key=lambda v:(-counts[v],v))

def generate(output):
    if len(EXCLUDED)!=len(RULES["excluded"]):raise ValueError("Repeated exclusion")
    if len({(r["source"],r["id"]) for r in RULES["names"]})!=len(RULES["names"]):raise ValueError("Repeated name correction")
    data=json.loads((ROOT/"catalog-seed/artist-aliases.json").read_text(encoding="utf-8"))
    directory=output/"music-catalog"
    directory.mkdir(parents=True,exist_ok=True)
    def write(key,rows):
        with (directory/(key+".tsv")).open("w",encoding="utf-8",newline="\n") as stream:
            for row in rows:
                if any(not isinstance(v,str) or any(ord(c)<32 for c in v) for v in row):
                    raise ValueError("Invalid catalog field")
                stream.write("\t".join(row)+"\n")
    live=ROOT/"catalog-seed/verified-live.json"
    if live.exists():
        snapshot=json.loads(live.read_bytes())
    else:
        with gzip.open(str(live)+".gz") as stream:
            snapshot=json.load(stream)
    reserved=data["spellings"]+data["aliases"]+data["initials"]
    data["spellings"].extend(learned_spellings(snapshot["items"],reserved))
    for key in ("spellings","aliases","initials"):
        if any(len(row)<2 or not all(v.strip() for v in row) for row in data[key]):
            raise ValueError("Invalid artist alias")
        write(key,data[key])
    write("excluded-placeholders",PLACEHOLDER_TITLES.items())
    for key,fields in (("excluded",("source","id","driveId")),("names",("source","id","before","artist","title","album"))):
        def records():
            for r in RULES[key]:
                fields_out=[r.get(k,"") for k in fields]
                b=BINDINGS.get(r["id"])
                if key=="excluded" and b and b[0]==r.get("driveId"):fields_out.extend(b[1:])
                yield fields_out
        write(key,records())
if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--resource-output",required=True,type=pathlib.Path)
    generate(parser.parse_args().resource_output)
