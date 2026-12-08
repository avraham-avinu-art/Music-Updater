#!/usr/bin/env python3
"""Recover ONLY missing compatible fields from existing, trusted CI artifacts.
No Drive requests; immutable source identity/revision; no overwrite on conflict."""
import collections,gzip,io,json,os,pathlib,runpy,subprocess,sys,time,unittest,zipfile
R=runpy.run_path("scripts/recover-file-inventory.py")
M=runpy.run_path("scripts/missing-fields-policy.py")
ROOT=pathlib.Path("catalog-seed");TARGET=ROOT/R["NAME"]
# Exact artifacts from the repository's approved scan workflows and prior recovery.
ARTIFACTS=[16142280020,16136486218,16128384874,16128264522,16128129270,16120694416,16085135412,16077213863,16055834247,16018602159,16018306293,16012914900,16005855713,15997761544,15992984081,15984854576,15982468706,15980531594,15979777742,15979032323,16144637866,16057655171,16051697582,16036111398,16026763748,15976745875]
WORKFLOWS={".github/workflows/fresh-missing-inventory.yml",".github/workflows/daily-missing-inventory.yml",".github/workflows/public-drive-catalog-scan.yml",".github/workflows/recover-full-inventory.yml"}
def gh(path):
    return subprocess.check_output(["gh","api",path],timeout=60)
def recent_artifact_ids(artifacts,repoid,current,limit=8):
    """Include completed and failed trusted scan outputs, never the current run."""
    result=[]
    for a in artifacts:
        run=a.get("workflow_run") or {}
        if a.get("name")!="fresh-missing-inventory" or a.get("expired") or not 0<a.get("size_in_bytes",0)<20*1024**2:continue
        if run.get("id")==current or run.get("repository_id")!=repoid or run.get("head_repository_id")!=repoid:continue
        if run.get("head_branch") not in ("main","scan/fresh-missing-20261206"):continue
        if type(a.get("id")) is int and a["id"] not in result:result.append(a["id"])
        if len(result)>=limit:break
    return result

def recover(catalog,base,inputs):
    allowed={R["key"](r):r for r in catalog}
    known={R["key"](r):r for r in base["observations"]}
    candidates=collections.defaultdict(list);counts=collections.defaultdict(collections.Counter)
    details=[]
    for artifact,inv in inputs:
        for row in inv.get("observations",[]):
            k=R["key"](row)
            if k in allowed and R["valid_time"](row) and R["valid_observation"](row):candidates[k].append((artifact,row))
    for k,row in allowed.items():
        old=known.get(k,{})
        needs=M["missing"](row,old)
        if not needs:continue
        compatible=[]
        for artifact,candidate in candidates.get(k,[]):
            if any(old.get(f) and candidate.get(f) and str(old[f]).lower()!=str(candidate[f]).lower() for f in ("size","md5")):
                counts[row["source"]]["conflictingIdentityObservations"]+=1;continue
            compatible.append((artifact,candidate))
        # Do not combine fields from incompatible candidate byte revisions.
        for identity in ("size","md5"):
            if len({str(v[identity]).lower() for _,v in compatible if v.get(identity)})>1:
                counts[row["source"]]["conflictingCandidates"]+=1;compatible=[];break
        if not compatible:continue
        updated=dict(old)
        pending=[]
        for field in ("size","durationMs","date"):
            if field not in needs:continue
            options=[(artifact,c) for artifact,c in compatible if c.get(field) and (field!="date" or c.get("dateKind")=="drive-created")]
            if len({c[field] for _,c in options})!=1:
                if options:counts[row["source"]]["conflicting_"+field]+=1
                continue
            artifact,c=max(options,key=lambda pair:pair[1]["checkedAt"])
            updated.update(dict(zip(("source","id","url","revision"),k)))
            updated.setdefault("method",c["method"]);updated.setdefault("md5",c.get("md5",""))
            updated[field]=c[field];updated["checkedAt"]=max(updated.get("checkedAt",0),c["checkedAt"])
            ev=dict(updated.get("fieldEvidence",{}))
            if field in c.get("fieldEvidence",{}):ev[field]=c["fieldEvidence"][field]
            elif field!="date":ev[field]=[c[field],c["method"],c["checkedAt"]]
            updated["fieldEvidence"]=ev
            if field=="date":
                for name in ("dateKind","datePrecision","driveFileId"):
                    if name in c:updated[name]=c[name]
            if field=="durationMs":
                for name in ("durationPrecisionMs","durationMethod"):
                    if name in c:updated[name]=c[name]
            pending.append({"source":row["source"],"id":row["id"],"field":field,"value":c[field],"artifact":artifact})
        if updated!=old and R["valid_observation"](updated) and R["valid_time"](updated):
            known[k]=updated
            details.extend(pending)
            for item in pending:counts[row["source"]]["new_"+item["field"]]+=1
    out={**base,"observations":sorted(known.values(),key=R["key"])}
    return out,{"bySource":{s:dict(v) for s,v in counts.items()},"recoveredFields":details}
def main():
    base=R["load_gzip"](TARGET.read_bytes());catalog=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))["items"]
    repo=os.environ["GITHUB_REPOSITORY"];repoid=int(os.environ["GITHUB_REPOSITORY_ID"]);inputs=[];failures=[]
    # Discover recent outputs, especially failed runs with unpushed checkpoints.
    current=int(os.environ["GITHUB_RUN_ID"])
    try:
        recent=json.loads(gh(f"repos/{repo}/actions/artifacts?name=fresh-missing-inventory&per_page=30"))["artifacts"]
        ids=list(dict.fromkeys(recent_artifact_ids(recent,repoid,current)+ARTIFACTS))
    except (ValueError,KeyError,subprocess.SubprocessError) as exc:
        failures.append({"phase":"recent-discovery","error":type(exc).__name__})
        ids=ARTIFACTS
    for aid in ids:
        try:
            a=json.loads(gh(f"repos/{repo}/actions/artifacts/{aid}"));run=a.get("workflow_run",{})
            if run.get("id")==current or a.get("expired") or run.get("repository_id")!=repoid or run.get("head_repository_id")!=repoid or not 0<a.get("size_in_bytes",0)<20*1024**2:raise ValueError("Unexpected artifact origin or size")
            details=json.loads(gh(f"repos/{repo}/actions/runs/{run['id']}"))
            if details.get("path") not in WORKFLOWS or details.get("event") not in ("push","schedule","workflow_run","workflow_dispatch"):raise ValueError("Unexpected workflow")
            raw=gh(f"repos/{repo}/actions/artifacts/{aid}/zip")
            if len(raw)>20*1024**2:raise ValueError("oversize")
            with zipfile.ZipFile(io.BytesIO(raw)) as z:
                names=[n for n in z.namelist() if n.rsplit("/",1)[-1]==R["NAME"]]
                if len(names)!=1 or z.getinfo(names[0]).file_size>20*1024**2:raise ValueError("Missing inventory")
                inputs.append((aid,R["load_gzip"](z.read(names[0]))))
            print("RECOVERY_ARTIFACT",aid,len(inputs[-1][1]["observations"]),flush=True)
        except Exception as exc:failures.append({"artifact":aid,"error":type(exc).__name__})
    out,report=recover(catalog,base,inputs);report.update(artifactsRead=len(inputs),artifactsRequested=len(ids),failures=failures,driveRequests=0,checkedAt=int(time.time()*1000))
    report["dateKinds"]=dict(collections.Counter(str(x.get("dateKind","unknown")) for x in catalog))
    index={R["key"](o):o for o in out["observations"]}
    report["missingAfter"]=dict(collections.Counter(field for row in catalog for field in M["missing"](row,index.get(R["key"](row),{}))))
    if out["observations"]!=base["observations"]:
        tmp=TARGET.with_suffix(".incoming");tmp.write_bytes(gzip.compress(json.dumps(out,ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0));tmp.replace(TARGET)
    pathlib.Path("recovered-missing-report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
    print("RECOVERY_RESULT",json.dumps({k:v for k,v in report.items() if k!="recoveredFields"},ensure_ascii=False),flush=True)
class Tests(unittest.TestCase):
    def test_recent_artifacts_exclude_current_and_forks(self):
        def artifact(aid,runid,branch="scan/fresh-missing-20261206",origin=1,expired=False):
            return {"id":aid,"name":"fresh-missing-inventory","size_in_bytes":123,"expired":expired,"workflow_run":{"id":runid,"repository_id":1,"head_repository_id":origin,"head_branch":branch}}
        self.assertEqual(recent_artifact_ids([artifact(1,10),artifact(2,9),artifact(3,8,origin=2),artifact(4,7,branch="untrusted"),artifact(5,6,expired=True),artifact(6,5,"main")],1,10),[2,6])
    def test_preserve_known_and_fill(self):
        now=int(time.time()*1000)
        row=dict(source="bot",id="s:1",url="https://example.invalid/a",revision="")
        old={**row,"checkedAt":now-1000,"method":"public-drive-viewer","size":123,"md5":""}
        good={**old,"checkedAt":now,"durationMs":456}
        bad={**good,"size":124}
        out,report=recover([row],{"version":1,"observations":[old],"attempts":[]},[(1,{"observations":[good,bad]})])
        self.assertEqual(out["observations"][0]["size"],123)
        self.assertEqual(out["observations"][0]["durationMs"],456)
        self.assertEqual(len(report["recoveredFields"]),1)
if __name__=="__main__":
    if "--self-test" in sys.argv:unittest.main(argv=["artifact-recovery"])
    else:main()
