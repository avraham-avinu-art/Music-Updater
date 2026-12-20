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
            and row.get("driveId")=="shirbot_row_"+row["id"][2:]
            and title in (row.get("title"),row.get("sourceTitle"))):return True
    binding=BINDINGS.get(row.get("id"))
    if row.get("source")=="bot" and binding and binding[0] in BOT_DRIVES:
        if row.get("botIdentity")==binding[1] or row.get("driveId")==binding[1]:return True
        if row.get("botRevision")==binding[2] and row.get("driveId")=="shirbot_row_"+row["id"][2:]:return True
    return ((row.get("source")=="bot" and row.get("driveId") in BOT_DRIVES)
            or (row.get("source")!="bot" and (row.get("source"),row.get("id")) in EXCLUDED))
def unauthorized_loss(old,new):
    new_ids={(r["source"],r["id"]) for r in new["items"]}
    return {(r["source"],r["id"]) for r in old["items"]
            if (r["source"],r["id"]) not in new_ids and not excluded(r)}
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
