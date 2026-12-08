#!/usr/bin/env python3
"""Resume missing Drive fields from normal public viewer and player controls.
Never request a direct download, save an audio file, replay private RPCs,
sign in, or switch routes to evade a provider denial. The browser may
buffer media as part of normal preview; pause and close as soon as measured.
"""
import argparse,collections,gzip,json,pathlib,re,runpy,time,unittest,urllib.parse
D=runpy.run_path("scripts/public-drive-details.py")
F=runpy.run_path("scripts/public-drive-catalog-scan.py")
R,P,REC,ROOT=D["R"],D["P"],D["REC"],D["ROOT"]
REPORT=pathlib.Path("public-drive-player-report.json")
STATE=ROOT/"public-drive-player-progress.json.gz"
FIELDS=("source","id","url","revision")
ORDER=R["SOURCE_ORDER"]
MAX_PREVIEW_BYTES=2*1024*1024
def read(path,default):
    return json.loads(path.read_text()) if path.is_file() else default
def safe_host(h):
    return any(h==d or h.endswith("."+d) for d in ("google.com","googleapis.com","gstatic.com","googleusercontent.com","googlevideo.com"))
def permit(url,resource,method):
    try:
        p=urllib.parse.urlsplit(url);host=p.hostname or ""
        if p.scheme!="https" or p.username or p.password or p.port not in (None,443):return False
        if not safe_host(host) or host in ("accounts.google.com","play.google.com"):return False
        if method not in ("GET","POST") or resource in ("websocket","eventsource"):return False
        if re.search(r"(?i)(?:^|/)(?:download|uc)(?:/|$)",p.path):return False
        q=urllib.parse.parse_qs(p.query)
        if "download" in q.get("export",[]) or "confirm" in q or "media" in q.get("alt",[]):return False
        return True
    except (ValueError,TypeError):return False
def is_viewer_resource(url,kind):
    p=urllib.parse.urlsplit(url);h=p.hostname or ""
    return h in ("drive.google.com","docs.google.com","drive.usercontent.google.com","content-workspacevideo-pa.googleapis.com") or (kind=="media" and safe_host(h))
def keep(k,ident,old,size,date,duration,precision,checked,calibrated):
    if size and old.get("size") and old["size"]!=size:return None,"size-conflict"
    if duration and old.get("durationMs") and abs(duration-old["durationMs"])>1500:return None,"duration-conflict"
    data={"size":size,**date}
    updated,status=F["retain"](k,ident,old,data,checked)
    if updated is None and status!="no-fields":return None,status
    if updated is None:updated={**dict(zip(FIELDS,k)),**old,"checkedAt":max(checked,old.get("checkedAt",0)),"method":old.get("method","public-drive-viewer"),"md5":old.get("md5","")}
    if calibrated and duration and not old.get("durationMs"):
        updated["durationMs"]=duration
        updated["durationPrecisionMs"]=precision
        updated["durationMethod"]="public-preview-player"
        updated.setdefault("fieldEvidence",{})["durationMs"]=[duration,"public-drive-viewer",checked]
    if not REC["valid_observation"](updated) or not REC["valid_time"](updated):return None,"no-verified-fields"
    return updated,"retained"
def main(limit,seconds):
    from playwright.sync_api import sync_playwright
    snapshot=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))
    inv=REC["load_gzip"]((ROOT/REC["NAME"]).read_bytes())
    entries=R["catalog_entries"](snapshot,inv)
    obs={REC["key"](x):x for x in inv["observations"]}
    oldstate=REC["load_gzip"](STATE.read_bytes()) if STATE.is_file() else {"version":1,"records":[]}
    past={REC["key"](x):x for x in oldstate["records"] if REC["key"](x) in entries}
    full=read(pathlib.Path("public-drive-catalog-report.json"),{})
    old=read(REPORT,{})
    details=read(D["OUT"],{})
    fresh=read(pathlib.Path("fresh-scan-report.json"),{})
    cooldown=max(D["metadata_deadline"](fresh,details),int(full.get("metadataRetryAt",0)),int(old.get("metadataRetryAt",0)),int(old.get("playerRetryAt",0)))
    now=int(time.time()*1000)
    report={"status":"starting","accountRequired":False,"downloadActions":0,"savedMediaFiles":0,"normalPreviewMayBuffer":True,
            "metadataRetryAt":max(D["metadata_deadline"](fresh,details),int(full.get("metadataRetryAt",0))),"playerRetryAt":int(old.get("playerRetryAt",0)),
            "startedAt":now,"attempted":0,"calibrationPassed":False,"newSizes":0,"newDates":0,"newDurations":0,"records":[]}
    metadata_progress=ROOT/"public-drive-catalog-progress.json.gz"
    dates=REC["load_gzip"](metadata_progress.read_bytes()) if metadata_progress.is_file() else {"version":1,"records":[]}
    datepast={REC["key"](x):x for x in dates["records"]}
    def checkpoint():
        counts=collections.defaultdict(collections.Counter)
        for k,(row,ident,_) in entries.items():
            x=obs.get(k,{});c=counts[row["source"]];c["total"]+=1
            c["missingSize"]+=not bool(x.get("size"));c["missingDuration"]+=not bool(x.get("durationMs"))
            c["missingDriveDate"]+=not bool(x.get("date") and x.get("dateKind")=="drive-created")
        report["remainingBySource"]={s:dict(counts[s]) for s in ORDER if s in counts}
        report["updatedAt"]=int(time.time()*1000)
        inv["observations"]=sorted(obs.values(),key=REC["key"])
        F["save"](ROOT/REC["NAME"],inv)
        F["save"](STATE,{"version":1,"records":sorted(past.values(),key=REC["key"])})
        REPORT.write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")
        if report["metadataRetryAt"]>int(details.get("metadataRetryAt",0)):
            details["metadataRetryAt"]=report["metadataRetryAt"]
            D["OUT"].write_text(json.dumps(details,indent=2,sort_keys=True)+"\n")
        print("PLAYER_PROGRESS",json.dumps({k:v for k,v in report.items() if k!="records"},sort_keys=True),flush=True)
    if now<cooldown:
        report.update(status="provider-cooldown",retryAt=cooldown);checkpoint();return
    def eligible(k):
        previous=past.get(k,{})
        existing=datepast.get(k,{})
        return now>=int(previous.get("retryAt",0)) and not (existing.get("status")=="http-404" and now<int(existing.get("retryAt",0)))
    # Revalidate ordinary player duration against existing independent measurements.
    controls=[]
    for source in ("news","bot"):
        group=[(k,v) for k,v in entries.items() if v[0]["source"]==source and v[2].get("size",0)>=MAX_PREVIEW_BYTES and 30000<=v[2].get("durationMs",0)<=1200000 and eligible(k)]
        if group:controls.append(group[0])
    queue=sorted([(k,v) for k,v in entries.items() if eligible(k) and not(v[2].get("size") and v[2].get("durationMs"))],
                 key=lambda x:(ORDER.index(x[1][0]["source"]),bool(x[1][2].get("size")),past.get(x[0],{}).get("checkedAt",0),x[0]))
    stop_at=time.monotonic()+seconds
    stop=False
    with sync_playwright() as pw:
        browser=pw.chromium.launch(channel="chrome",headless=True)
        try:
            for control,(k,(row,ident,known)) in [(True,x) for x in controls]+[(False,x) for x in queue]:
                if stop or report["attempted"]>=limit or time.monotonic()>=stop_at:break
                if not control and not report["calibrationPassed"]:
                    report["status"]="duration-calibration-unresolved";break
                if control and report["calibrationPassed"]:continue
                context=browser.new_context(locale="en-US",timezone_id="Asia/Jerusalem",accept_downloads=False,service_workers="block")
                # Set preload to metadata as early as possible, and stop any
                # autoplay once metadata is available. Never click Download.
                context.add_init_script("""() => {
                  const tune=e=>{if(e instanceof HTMLMediaElement){e.preload='metadata';e.addEventListener('loadedmetadata',()=>e.pause(),{once:true});}};
                  const begin=()=>{document.querySelectorAll('audio,video').forEach(tune);new MutationObserver(ms=>{for(const m of ms)for(const n of m.addedNodes)if(n.nodeType===1){tune(n);n.querySelectorAll('audio,video').forEach(tune);}}).observe(document.documentElement,{childList:true,subtree:true});};
                  if(document.documentElement)begin();else document.addEventListener('DOMContentLoaded',begin,{once:true});
                }""")
                state={"metadataDenied":False,"playerDenied":False,"retry":0,"previewBytes":0,"blocked":collections.Counter(),"downloadAttempt":False}
                def route_handler(route):
                    req=route.request
                    if not state["metadataDenied"] and not state["playerDenied"] and state["previewBytes"]<MAX_PREVIEW_BYTES and permit(req.url,req.resource_type,req.method):
                        route.continue_()
                    else:
                        p=urllib.parse.urlsplit(req.url)
                        state["blocked"][(p.hostname or "",req.resource_type)]+=1
                        route.abort()
                context.route("**/*",route_handler)
                def response(res):
                    req=res.request
                    relevant=is_viewer_resource(req.url,req.resource_type)
                    retry=res.headers.get("retry-after")
                    if relevant and (res.status in (401,403,429) or (res.status>=400 and retry)):
                        state["retry"]=max(state["retry"],R["retry_deadline"](retry,int(time.time()*1000),3600))
                        if req.resource_type=="document" or urllib.parse.urlsplit(req.url).hostname=="drive.google.com" and req.resource_type not in ("media",):
                            state["metadataDenied"]=True
                        else:state["playerDenied"]=True
                context.on("response",response)
                def finished(req):
                    try:
                        res=req.response()
                        ct=(res.headers.get("content-type","") if res else "").lower()
                        if req.resource_type=="media" or ct.startswith(("audio/","video/")) or "range" in req.headers:
                            state["previewBytes"]+=max(0,req.sizes().get("responseBodySize",0))
                    except Exception:pass
                context.on("requestfinished",finished)
                page=context.new_page()
                def cancel_download(download):
                    state["downloadAttempt"]=True
                    try:download.cancel()
                    except Exception:pass
                page.on("download",cancel_download)
                rec={**dict(zip(FIELDS,k)),"driveFileId":ident[0],"control":control,"checkedAt":int(time.time()*1000)}
                report["attempted"]+=1
                try:
                    res=page.goto(D["public_file_url"](ident),wait_until="domcontentloaded",timeout=25000)
                    rec["httpStatus"]=res.status if res else 0
                    page.wait_for_timeout(1500)
                    if state["metadataDenied"] or state["playerDenied"]:rec["status"]="provider-denied"
                    elif not res or res.status!=200:rec["status"]="http-"+str(rec["httpStatus"])
                    else:
                        body=page.locator("body").inner_text(timeout=5000)
                        if re.search(r"too many users have viewed or downloaded|download quota exceeded|rate limit exceeded|too many requests|you need access|request access|access denied|unusual traffic|verify (?:that )?you are human",body,re.I):
                            state["metadataDenied"]=True;state["retry"]=int(time.time()*1000)+6*3600000
                            rec["status"]="preview-access-denied"
                        elif P["identity"]({"url":page.url})!=ident:rec["status"]="identity-mismatch"
                        else:
                            html=res.body() if res.headers.get("content-type","").lower().startswith("text/html") else b""
                            if len(html)>2*1024*1024 or P["viewer_item"](html,ident[0]) is None:
                                rec["status"]="identity-not-verified"
                            else:
                                size=P["ENRICH"]["drive_view_size"](html,ident[0])
                                player=D["player_duration"](page)
                                if not player.get("available") and not state["metadataDenied"] and not state["playerDenied"]:
                                    player=D["player_duration"](page,attempt_open=True)
                                until=time.monotonic()+5
                                while not player.get("available") and time.monotonic()<until and not state["metadataDenied"] and not state["playerDenied"] and state["previewBytes"]<MAX_PREVIEW_BYTES:
                                    page.wait_for_timeout(250);player=D["player_duration"](page)
                                for frame in page.frames:
                                    try:frame.evaluate("()=>document.querySelectorAll('audio,video').forEach(e=>e.pause())")
                                    except Exception:pass
                                raw={} if state["metadataDenied"] or state["playerDenied"] else D["details"](page)
                                date=F["explicit_date"](html,ident)
                                visible=F["date_value"](raw.get("created",""))
                                if visible and not date:date=visible
                                elif visible and date and D["parse_created"](raw.get("created","")) and abs(visible["date"]-date["date"])>=86400000:date={}
                                ui_size=D["parse_size"](raw.get("size",""))
                                if ui_size and size and ui_size!=size:raise ValueError("Conflicting exact size")
                                size=size or ui_size
                                duration=player.get("durationMs",0)
                                precision=player.get("precisionMs",1000)
                                if not duration:duration=D["parse_duration"](raw.get("duration",""));precision=1000
                                if control and not state["metadataDenied"] and not state["playerDenied"] and not state["downloadAttempt"] and size==known.get("size") and duration and abs(duration-known.get("durationMs",0))<=1500:
                                    report["calibrationPassed"]=True
                                rec.update(player=player,sizeBytes=size,visibleFields=sorted(raw),dateVerified=bool(date),frames=D["ui_evidence"](page))
                                if not state["metadataDenied"] and not state["playerDenied"] and not state["downloadAttempt"] and P["identity"]({"url":page.url})==ident:
                                    updated,status=keep(k,ident,obs.get(k,{}),size,date,duration,precision,int(time.time()*1000),report["calibrationPassed"])
                                    rec["status"]=status
                                    if updated:
                                        previous=obs.get(k,{})
                                        for field,counter in (("size","newSizes"),("date","newDates"),("durationMs","newDurations")):
                                            report[counter]+=int(not previous.get(field) and bool(updated.get(field)))
                                        obs[k]=updated
                                else:rec["status"]="provider-denied-or-download-cancelled"
                except Exception as error:rec.update(status="browser-error",errorType=type(error).__name__)
                finally:
                    rec["previewBytesObserved"]=state["previewBytes"]
                    rec["blockedResourceKinds"]=[{"host":h,"kind":kind,"count":n} for (h,kind),n in state["blocked"].most_common(8)]
                    rec["downloadCancelled"]=state["downloadAttempt"]
                    report["records"].append(rec)
                    rec["retryAt"]=int(time.time()*1000)+(7 if rec["status"]=="http-404" else 1)*86400000
                    if not control:past[k]=rec
                    if state["metadataDenied"]:report["metadataRetryAt"]=max(report["metadataRetryAt"],state["retry"]);stop=True
                    if state["playerDenied"]:report["playerRetryAt"]=max(report["playerRetryAt"],state["retry"]);stop=True
                    if state["downloadAttempt"]:stop=True
                    if stop:report["status"]="provider-denied-or-preview-stopped"
                    else:report["status"]="batch-progress"
                    context.close()
                    checkpoint()
                time.sleep(2)
        finally:browser.close()
    if report["status"]=="batch-progress":report["status"]="batch-finished" if report["calibrationPassed"] else "duration-calibration-unresolved"
    if report["status"]=="starting":report["status"]="no-eligible-preview"
    checkpoint()
class Tests(unittest.TestCase):
    def test_download_vs_preview(self):
        self.assertTrue(permit("https://drive.google.com/file/d/abcdefghij/view","document","GET"))
        self.assertTrue(permit("https://content-workspacevideo-pa.googleapis.com/viewer","xhr","POST"))
        self.assertFalse(permit("https://drive.usercontent.google.com/download?id=abcdefghij","document","GET"))
        self.assertFalse(permit("https://drive.google.com/uc?id=abcdefghij","fetch","GET"))
        self.assertFalse(permit("https://www.googleapis.com/drive/v3/files/abcdefghij?alt=media","fetch","GET"))
        self.assertFalse(permit("https://accounts.google.com/signin","document","GET"))
        self.assertFalse(permit("https://drive.google.com.example.org/file/d/abcdefghij/view","document","GET"))
    def test_retain_only_valid_measurement(self):
        now=int(time.time()*1000)
        k=("bot","x","https://drive.google.com/file/d/abcdefghij/view","")
        ident=("abcdefghij","")
        old={"size":4000,"method":"public-drive-viewer","md5":"","checkedAt":now-1000}
        out,status=keep(k,ident,old,4000,{},192000,1000,now,True)
        self.assertEqual(out["durationMs"],192000)
        self.assertEqual(out["durationPrecisionMs"],1000)
        self.assertEqual(out["fieldEvidence"]["durationMs"],[192000,"public-drive-viewer",now])
        out,status=keep(k,ident,old,4000,{},192000,1000,now,False)
        self.assertNotIn("durationMs",out)
        self.assertIsNone(keep(k,ident,old,5000,{},192000,1000,now,True)[0])
if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("--self-test",action="store_true");p.add_argument("--limit",type=int,default=40);p.add_argument("--seconds",type=int,default=900)
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["preview-player"])
    else:main(max(1,min(a.limit,100)),max(30,min(a.seconds,1800)))
