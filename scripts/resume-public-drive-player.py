#!/usr/bin/env python3
"""Bounded continuation of the already calibrated public-player scanner.

Run serially under the shared GitHub concurrency lock. Resume after an actual
persisted metadata/player pause, not after a download-only quota. Never modify
a provider deadline to make it eligible. Checkpoint every batch and let the
existing scheduled workflow handle work outside this job's time budget.
"""
import argparse,json,pathlib,subprocess,time,unittest
from datetime import datetime,timezone
REPORT=pathlib.Path("public-drive-player-report.json")
OUT=pathlib.Path("public-drive-continuation-report.json")
FIELDS=("public-drive-player-report.json","public-drive-details-report.json","public-drive-catalog-report.json",
        "public-drive-size-report.json","public-drive-folder-report.json")
def read(path):
    path=pathlib.Path(path)
    return json.loads(path.read_text()) if path.is_file() else {}
def deadline(fresh,reports):
    pause=fresh.get("paused_families",{}).get("drive","")
    download=0 if pause=="consecutive-file-quota" else int(fresh.get("retry_at_ms",{}).get("drive",0))
    return max([download]+[int(r.get("metadataRetryAt",0)) for r in reports]+[int(r.get("playerRetryAt",0)) for r in reports])
def next_action(now,end,due,wait):
    if end-now<45:return "budget-exhausted"
    if due<=now:return "scan"
    if not wait or due+45>end:return "deferred-to-schedule"
    return "waiting-for-provider"
def checkpoint(report):
    report["updatedAt"]=int(time.time()*1000)
    OUT.write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")
    print("CONTINUATION",json.dumps(report,sort_keys=True),flush=True)
def push():
    # Exact inventory and report paths only, non-force push.
    paths=[str(p) for p in (OUT,REPORT,pathlib.Path("public-drive-details-report.json"),
        pathlib.Path("catalog-seed/file-details-20261203.json.gz"),
        pathlib.Path("catalog-seed/public-drive-player-progress.json.gz")) if p.is_file()]
    subprocess.run(["git","add",*paths],check=True)
    diff=subprocess.run(["git","diff","--cached","--quiet"])
    if diff.returncode==1:
        subprocess.run(["git","-c","user.name=github-actions","-c","user.email=github-actions@users.noreply.github.com",
                        "commit","-m","Checkpoint resumable public player completion"],check=True)
        subprocess.run(["python3","scripts/push-scan-checkpoint.py"],check=True)
    elif diff.returncode!=0:raise RuntimeError("git diff failed")
def main(seconds,limit,wait,git_checkpoint):
    end=time.time()+seconds
    previous=read(OUT)
    local_due=int(previous.get("localYieldRetryAt",0)) if previous.get("methodRevision")=="bounded-visible-details-v2" else 0
    if local_due>int(time.time()*1000):
        print("LOCAL_LOW_YIELD_RETRY",datetime.fromtimestamp(local_due/1000,timezone.utc).isoformat(),flush=True)
        return
    report={"methodRevision":"bounded-visible-details-v2","zeroYieldBatches":0,"localYieldRetryAt":0,"status":"starting","batches":0,"attempted":0,"newDurations":0,"newSizes":0,"newDates":0,
            "downloadActions":0,"savedMediaFiles":0,"startedAt":int(time.time()*1000),"providerPauses":0}
    def save():
        checkpoint(report)
        if git_checkpoint:push()
    while True:
        now=time.time()
        due=deadline(read("fresh-scan-report.json"),[read(p) for p in FIELDS])/1000
        action=next_action(now,end,due,wait)
        if action!="scan":
            report.update(status=action,nextEligibleAt=int(due*1000))
            save()
            if action!="waiting-for-provider":return
            # This is a local sleep only. No requests during a provider pause.
            print("NEXT_PUBLIC_PREVIEW_ELIGIBLE",datetime.fromtimestamp(due,timezone.utc).isoformat(),flush=True)
            time.sleep(max(1,min(60,due-time.time())))
            # Avoid one commit per minute while waiting. The next loop can
            # re-evaluate the same recorded deadline without provider traffic.
            while time.time()<due and time.time()+45<end:
                time.sleep(max(1,min(60,due-time.time())))
            continue
        report.update(status="scanning",nextEligibleAt=0)
        checkpoint(report) # local status only; publish with the completed batch
        budget=max(30,min(1800,int(end-time.time())-15))
        subprocess.run(["python3","-u","scripts/public-drive-player-scan.py","--limit",str(limit),"--seconds",str(budget)],check=True)
        last=read(REPORT)
        report["batches"]+=1
        for k in ("attempted","newDurations","newSizes","newDates","downloadActions","savedMediaFiles"):
            report[k]+=int(last.get(k,0))
        report["remainingBySource"]=last.get("remainingBySource",{})
        report["lastBatchStatus"]=last.get("status")
        new_fields=sum(int(last.get(k,0)) for k in ("newDurations","newSizes","newDates"))
        report["zeroYieldBatches"]=0 if new_fields else report["zeroYieldBatches"]+1
        report["lastStatusCounts"]=last.get("statusCounts",{})
        report["lastLoadingWithoutPlayer"]=last.get("loadingWithoutPlayer",0)
        status=last.get("status")
        if status in ("provider-cooldown","provider-denied-or-preview-stopped"):
            # A real response may require another pause. Cap each invocation's
            # repeat attempts; the regular schedule remains the next owner.
            report["providerPauses"]+=1
            new_due=deadline(read("fresh-scan-report.json"),[read(p) for p in FIELDS])/1000
            if report["providerPauses"]>=2 or new_due<=time.time() or not wait:
                report.update(status="deferred-to-schedule",nextEligibleAt=int(new_due*1000));save();return
            # Save once with the actual retry state instead of first publishing
            # a misleading scanning status and then immediately pushing again.
            report.update(status="waiting-for-provider",nextEligibleAt=int(new_due*1000))
            continue
        if status=="no-eligible-preview" or not last.get("attempted"):
            report["status"]="no-eligible-preview";save();return
        if not last.get("processedBatchRows",0):
            report["status"]="no-progress-in-batch";save();return
        # An unsuccessful calibration is not a reason to spin on controls.
        # Date/size observations may still have been retained.
        if status=="duration-calibration-unresolved":
            report["status"]=status;save();return
        if report["zeroYieldBatches"]>=2:
            # Two successive unsuccessful batches are a method-quality problem,
            # not a successful scan. Save the diagnosis and leave other sources eligible.
            report.update(status="low-yield-paused",localYieldRetryAt=int(time.time()*1000)+6*3600000)
            save();return
        report["status"]="batch-finished"
        save()
        time.sleep(3)
class Tests(unittest.TestCase):
    def test_independent_download_quota(self):
        self.assertEqual(deadline({"paused_families":{"drive":"consecutive-file-quota"},"retry_at_ms":{"drive":9999}},[{"metadataRetryAt":100}]),100)
        self.assertEqual(deadline({"paused_families":{"drive":"provider-retry-after"},"retry_at_ms":{"drive":9999}},[{"metadataRetryAt":100}]),9999)
        self.assertEqual(deadline({},[{"metadataRetryAt":100},{"playerRetryAt":200}]),200)
    def test_local_wait_no_request(self):
        self.assertEqual(next_action(10,1000,200,True),"waiting-for-provider")
        self.assertEqual(next_action(10,1000,200,False),"deferred-to-schedule")
        self.assertEqual(next_action(200,1000,200,True),"scan")
        self.assertEqual(next_action(10,200,199,True),"deferred-to-schedule")
        self.assertEqual(next_action(10,30,0,True),"budget-exhausted")
if __name__=="__main__":
    ap=argparse.ArgumentParser();ap.add_argument("--self-test",action="store_true");ap.add_argument("--seconds",type=int,default=10800)
    ap.add_argument("--limit",type=int,default=40);ap.add_argument("--wait",action="store_true");ap.add_argument("--git-checkpoint",action="store_true")
    a=ap.parse_args()
    if a.self_test:unittest.main(argv=["preview-continuation"])
    else:main(max(60,min(a.seconds,11700)),max(5,min(a.limit,100)),a.wait,a.git_checkpoint)
