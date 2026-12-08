#!/usr/bin/env python3
"""Classify exact-content Bot duplicate candidates using only saved evidence.
No provider requests. No audio reads. No catalog mutation. A matching MD5
and positive size establish a recorded byte-identity candidate, not that
the current source file is unchanged or designated a backup.
"""
import collections,gzip,json,pathlib,re,sys,unicodedata,unittest,runpy
R=runpy.run_path("scripts/recover-file-inventory.py")
def norm(value):
    text=unicodedata.normalize("NFKC",str(value or ""))
    text="".join(c for c in text if not unicodedata.category(c).startswith("M"))
    return " ".join(text.replace("\u05f3","'").replace("\u05f4",'"').casefold().split())
def date_fields(row):
    return {k:row.get(k) for k in ("date","dateEnd","dateKind","archiveMonthId","archiveMonthLabel") if row.get(k)}
def conflict(a,b):
    out=[]
    for k in ("title","artist","album"):
        av,bv=norm(a.get(k)),norm(b.get(k))
        if av and bv and av!=bv:out.append(k)
    if a.get("archiveMonthId") and b.get("archiveMonthId") and a["archiveMonthId"]!=b["archiveMonthId"]:out.append("archive-month")
    if a.get("date") and b.get("date") and (a.get("dateEnd",0) or a["date"])<b["date"]:out.append("date-range")
    elif a.get("date") and b.get("date") and (b.get("dateEnd",0) or b["date"])<a["date"]:out.append("date-range")
    return out
def identify(catalog,inventory):
    exact={R["key"](x):x for x in inventory["observations"] if R["valid_observation"](x) and R["valid_time"](x)}
    groups=collections.defaultdict(list);missing_hash=0
    for row in catalog:
        if row.get("source")!="bot":continue
        o=exact.get(R["key"](row),{})
        md5=str(o.get("md5","")).lower();size=o.get("size",0)
        if not re.fullmatch("[0-9a-f]{32}",md5) or not size or not row.get("driveId"):
            missing_hash+=1;continue
        groups[(md5,size)].append((row,o))
    result=[]
    for (md5,size),members in sorted(groups.items()):
        if len({row["driveId"] for row,o in members})<2:continue
        issues=set()
        for i,(row,o) in enumerate(members):
            for other,p in members[i+1:]:
                issues.update(conflict(row,other))
                if o.get("durationMs") and p.get("durationMs") and o["durationMs"]!=p["durationMs"]:issues.add("duration")
                if not all(norm(row.get(k)) and norm(other.get(k)) for k in ("title","artist")):issues.add("incomplete-title-or-artist")
        # Prefer the row with authoritative archive membership and a known
        # date; do not use lower serial to infer a real publication date.
        def quality(member):
            row,o=member
            return (-bool(row.get("archiveMonthId")),-bool(row.get("date")),-bool(o.get("durationMs")),
                    int(row["id"][2:]) if re.fullmatch(r"s:\d+",row["id"]) else 10**12,row["id"])
        ordered=sorted(members,key=quality)
        result.append({"md5":md5,"size":size,"status":"requires-metadata-review" if issues else "candidate-compatible-observed-bytes",
            "issues":sorted(issues),"proposedCanonical":None if issues else ordered[0][0]["id"],
            "members":[{"id":r["id"],"driveId":r["driveId"],"title":r.get("title"),"artist":r.get("artist"),"album":r.get("album"),
                        "dateEvidence":date_fields(r),"durationMs":o.get("durationMs",0),"method":o.get("method"),"checkedAt":o.get("checkedAt")} for r,o in ordered]})
    return {"botRows":sum(r.get("source")=="bot" for r in catalog),"rowsWithoutRecordedHashAndSize":missing_hash,
            "distinctCopyGroups":len(result),"compatibleCandidates":sum(not g["issues"] for g in result),
            "requiresReview":sum(bool(g["issues"]) for g in result),"issueCounts":dict(collections.Counter(k for g in result for k in g["issues"])),
            "providerRequests":0,"audioRequests":0,"catalogModified":False,"groups":result}
class Tests(unittest.TestCase):
    def test_conflicts(self):
        self.assertEqual(conflict({"title":"x","artist":"a","archiveMonthId":"m1"},{"title":"x","artist":"a","archiveMonthId":"m2"}),["archive-month"])
        self.assertEqual(conflict({"title":"X","artist":"A","date":5,"dateEnd":10},{"title":"x","artist":"a","date":9}),[])
        self.assertEqual(conflict({"title":"x","artist":"a","date":1},{"title":"x","artist":"b","date":2}),["artist","date-range"])
if __name__=="__main__":
    if "--self-test" in sys.argv:unittest.main(argv=[sys.argv[0]])
    else:
        catalog=json.loads(gzip.decompress(pathlib.Path(sys.argv[1]).read_bytes()))["items"]
        inv=json.loads(gzip.decompress(pathlib.Path(sys.argv[2]).read_bytes()))
        report=identify(catalog,inv)
        pathlib.Path("bot-exact-copy-metadata-report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
        print(json.dumps({k:v for k,v in report.items() if k!="groups"},ensure_ascii=False,indent=2))
