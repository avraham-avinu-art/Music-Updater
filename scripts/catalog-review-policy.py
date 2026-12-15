#!/usr/bin/env python3
"""One reviewed manifest supplies both host loss checks and compiled device rules."""
import argparse,json,pathlib
ROOT=pathlib.Path(__file__).resolve().parents[1]
MANIFEST=ROOT/"catalog-seed/reviewed-catalog-cleanup.json"
RULES=json.loads(MANIFEST.read_text(encoding="utf-8"))
if RULES.get("version")!=1:raise ValueError("Unknown reviewed catalog policy")
EXCLUDED={(r["source"],r["id"]) for r in RULES["excluded"]}
BOT_DRIVES={r["driveId"] for r in RULES["excluded"] if r["source"]=="bot"}
def excluded(row):
    return ((row.get("source")=="bot" and row.get("driveId") in BOT_DRIVES)
            or (row.get("source")!="bot" and (row.get("source"),row.get("id")) in EXCLUDED))
def unauthorized_loss(old,new):
    new_ids={(r["source"],r["id"]) for r in new["items"]}
    return {(r["source"],r["id"]) for r in old["items"]
            if (r["source"],r["id"]) not in new_ids and not excluded(r)}
def java_string(s):
    if not isinstance(s,str) or any(ord(c)<32 for c in s):raise ValueError("Invalid reviewed field")
    return json.dumps(s,ensure_ascii=False)
def generate(output):
    data=json.loads((ROOT/"catalog-seed/artist-aliases.json").read_text(encoding="utf-8"))
    directory=output/"com/musicupdater/app"
    directory.mkdir(parents=True,exist_ok=True)
    source=["package com.musicupdater.app;", "final class ArtistAliases {"]
    for key,name in [("spellings","SPELLINGS"),("aliases","FORMS"),("initials","INITIALS")]:
        source.append("    static final String[][] "+name+" = {")
        for row in data[key]:
            if len(row)<2 or not all(v.strip() for v in row):raise ValueError("Invalid artist alias")
            source.append("        {"+", ".join(map(java_string,row))+"},")
        source.append("    };")
    (directory/"ArtistAliases.java").write_text("\n".join(source+["}",""]),encoding="utf-8")
    def array(name,rows,fields):
        return "    static final String[][] "+name+" = {\n"+",\n".join(
            "        {"+", ".join(java_string(r.get(k,"")) for k in fields)+"}" for r in rows)+"\n    };\n"
    if len(EXCLUDED)!=len(RULES["excluded"]):raise ValueError("Repeated exclusion")
    if len({(r["source"],r["id"]) for r in RULES["names"]})!=len(RULES["names"]):raise ValueError("Repeated name correction")
    target=output/"com/musicupdater/app/ReviewedCatalogRules.java"
    target.parent.mkdir(parents=True,exist_ok=True)
    target.write_text("package com.musicupdater.app;\n/** Generated from reviewed-catalog-cleanup.json; do not edit. */\nfinal class ReviewedCatalogRules {\n"+
        array("EXCLUSIONS",RULES["excluded"],("source","id","driveId"))+
        array("NAMES",RULES["names"],("source","id","before","artist","title","album"))+"}\n",encoding="utf-8")
if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("--java-output",required=True,type=pathlib.Path)
    generate(p.parse_args().java_output)
