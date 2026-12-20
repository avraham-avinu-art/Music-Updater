#!/usr/bin/env python3
"""Resume missing Drive fields from normal public viewer and player controls.
Never request a direct download, save an audio file, replay private RPCs,
sign in, or switch routes to evade a provider denial. The browser may
buffer media as part of normal preview; pause and close as soon as measured.
"""
import argparse,collections,datetime,gzip,json,pathlib,re,runpy,time,unittest,urllib.parse
from zoneinfo import ZoneInfo
D=runpy.run_path("scripts/public-drive-details.py")
D["LABELS"]["modified"]=r"(?i)^(?:modified|last modified|date modified|תאריך שינוי|שונה לאחרונה|תאריך שינוי אחרון)$"
F=runpy.run_path("scripts/public-drive-catalog-scan.py")
R,P,REC,ROOT=D["R"],D["P"],D["REC"],D["ROOT"]
REPORT=pathlib.Path("public-drive-player-report.json")
STATE=ROOT/"public-drive-player-progress.json.gz"
FIELDS=("source","id","url","revision")
ORDER=R["SOURCE_ORDER"]
MAX_PREVIEW_BYTES=2*1024*1024
# VISIBLE_VIEWER_V3: missing-only, actual visible controls, independent date slots.
def select_batch(candidates,limit,missing,assigned_bot):
    """Keep the smaller sources first for audio work; give date-only Bot
    records a small, independent budget in both groups, without replaying audio."""
    quota=min(8,limit//5)
    if not quota:return candidates[:limit]
    groups=[[],[]]
    for item in candidates:
        row,_,known=item[1]
        if row.get("source")=="bot" and missing(row,known)=={"date"}:
            groups[0 if assigned_bot(row) else 1].append(item)
    reserved=[]
    while len(reserved)<quota and any(groups):
        for group in groups:
            if group and len(reserved)<quota:reserved.append(group.pop(0))
    keys={k for k,_ in reserved}
    ordinary=[item for item in candidates if item[0] not in keys]
    # Interleave the independent metadata work so an inaccessible audio file
    # does not consume the whole time budget before either group is reached.
    out=[]
    stride=max(1,(limit-len(reserved))//max(1,len(reserved)))
    for i,item in enumerate(ordinary[:limit-len(reserved)]):
        out.append(item)
        if reserved and (i+1)%stride==0:out.append(reserved.pop(0))
    out.extend(reserved)
    return out[:limit]

def viewer_state(frames):
    labels={str(label).casefold() for f in frames for label in f.get("labels",[])}
    return {"loading":any(f.get("loading") for f in frames if f.get("host") in ("drive.google.com","docs.google.com")),
            "unavailable":any(f.get("previewUnavailable") for f in frames),
            "details":any("detail" in label or "information" in label or label in ("פרטים","פרטי הקובץ","מידע על הקובץ") for label in labels),
            "more":any(label in ("more","more actions","more options","פעולות נוספות") for label in labels),
            "player":any(f.get("audioElements",0)>0 for f in frames) or bool(labels&{"play","play audio","pause","נגן","הפעל"})}

def metadata_views(page,needs,preview_size,preview_date,can_continue,stop_at):
    views=[("preview-visible",D["read_visible_fields"](page))]
    def still_missing():
        size,date,_,_=choose_metadata(preview_size,preview_date,views)
        return ("size" in needs and not size) or ("date" in needs and not date)
    if not still_missing() or not can_continue():return views,False
    state=viewer_state(D["ui_evidence"](page))
    names=[r"^(?:View|Show|File) details$",r"^File information$",r"^Details$",r"^פרטי הקובץ$",r"^פרטים$",r"^מידע על הקובץ$"]
    opened=False
    if state["details"] and can_continue():
        opened=D["frame_click"](page,names)
    if not opened and state["more"] and can_continue():
        if D["frame_click"](page,[r"^More actions$",r"^More options$",r"^More$",r"^פעולות נוספות$"]) and can_continue():
            opened=D["frame_click"](page,names)
    if opened:
        until=min(stop_at,time.monotonic()+3)
        while can_continue() and time.monotonic()<until:
            page.wait_for_timeout(500)
            view=("file-details",D["read_visible_fields"](page))
            if view not in views:views.append(view)
            if not still_missing():break
    return views,opened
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
def choose_metadata(preview_size,preview_date,views):
    """Per-field alternatives; one absent/conflicting field does not erase the other."""
    sizes=[]
    dates=[]
    if preview_size:sizes.append(("preview-html",preview_size))
    modified=[]
    if preview_date and preview_date.get("verifiedDriveModified"):modified.append(("preview-html",preview_date["verifiedDriveModified"]))
    elif preview_date:dates.append(("preview-html",preview_date))
    for route,raw in views:
        size=D["parse_size"](raw.get("size",""))
        date=F["date_value"](raw.get("created",""))
        if size:sizes.append((route,size))
        mod=F["date_value"](raw.get("modified",""))
        if mod:modified.append((route,mod["date"]))
        if date:dates.append((route,date))
    sources={}
    conflicts=[]
    size=0
    date={}
    if sizes:
        if len({n for _,n in sizes})==1:
            size=sizes[0][1]
            sources["size"]=list(dict.fromkeys(route for route,_ in sizes))
        else:conflicts.append("size")
    if dates:
        days={datetime.datetime.fromtimestamp(v["date"]/1000,ZoneInfo("Asia/Jerusalem")).date() for _,v in dates}
        stamps={v["date"] for _,v in dates if v.get("datePrecision")=="timestamp"}
        if len(days)==1 and len(stamps)<=1:
            date=next((v for _,v in dates if v.get("datePrecision")=="timestamp"),dates[0][1])
            sources["date"]=list(dict.fromkeys(route for route,_ in dates))
        else:conflicts.append("date")
    elif modified:
        if len({stamp for _,stamp in modified})==1:
            date={"verifiedDriveModified":modified[0][1]}
            sources["verifiedDriveModified"]=[r for r,_ in modified]
        else:conflicts.append("date")
    return size,date,sources,conflicts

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
    if not any(updated.get(f) and not old.get(f) for f in ("size","durationMs","date","verifiedDriveModified")):return None,"no-new-fields"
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
    size_prior=read(pathlib.Path("public-drive-size-report.json"),{})
    folder_prior=read(pathlib.Path("public-drive-folder-report.json"),{})
    metadata_deadline=max(D["metadata_deadline"](fresh,details),*(int(v.get("metadataRetryAt",0)) for v in (full,old,size_prior,folder_prior)))
    cooldown=max(metadata_deadline,int(old.get("playerRetryAt",0)))
    now=int(time.time()*1000)
    report={"status":"starting","accountRequired":False,"downloadActions":0,"savedMediaFiles":0,"normalPreviewMayBuffer":True,
            "metadataRetryAt":metadata_deadline,"playerRetryAt":int(old.get("playerRetryAt",0)),
            "startedAt":now,"attempted":0,"calibrationPassed":True,"calibrationBasis":"previous verified public-player controls in 47973915234 and 48009861393","newSizes":0,"newDates":0,"newDurations":0,"records":[]}
    metadata_progress=ROOT/"public-drive-catalog-progress.json.gz"
    dates=REC["load_gzip"](metadata_progress.read_bytes()) if metadata_progress.is_file() else {"version":1,"records":[]}
    datepast={REC["key"](x):x for x in dates["records"]}
    def checkpoint():
        counts=collections.defaultdict(collections.Counter)
        for k,(row,ident,_) in entries.items():
            x=obs.get(k,{});c=counts[row["source"]];c["total"]+=1
            c["missingSize"]+=not F["MISSING"]["known_size"](row,x);c["missingDuration"]+=not F["MISSING"]["known_duration"](row,x)
            c["missingDriveDate"]+=not F["MISSING"]["known_drive_upload"](row,x)
            c["missingUsableDate"]+=not F["MISSING"]["known_usable_date"](row,x)
            if row["source"]=="bot":
                group="assigned" if F["MISSING"]["assigned_bot"](row) else "unassigned"
                c[group+"Rows"]+=1
                c[group+"UploadDateMissing"]+=not F["MISSING"]["known_date"](row,x)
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
    # First use public list observations (imported by the workflow). A file
    # preview remains an independent fallback for missing size/date, and
    # playback is only ever needed for a missing duration. Never revisit a
    # complete record or reopen a control whose duration was already known.
    controls=[]
    missing=F["MISSING"]["missing"]
    priority=F["MISSING"]["priority"]
    candidates=sorted([(k,v) for k,v in entries.items() if eligible(k) and missing(v[0],v[2])],
                 key=lambda x:(priority(x[1][0],x[1][2]),ORDER.index(x[1][0]["source"]),
                               past.get(x[0],{}).get("checkedAt",0),x[0]))
    queue=select_batch(candidates,limit,missing,F["MISSING"]["assigned_bot"])
    report["metadataFallbackCandidates"]=sum("durationMs" not in missing(v[0],v[2]) for _,v in candidates)
    report["audioCompletionCandidates"]=sum("durationMs" in missing(v[0],v[2]) for _,v in candidates)
    report["assignedBotDatesPending"]=sum(F["MISSING"]["assigned_bot"](v[0]) and "date" in missing(v[0],v[2]) for v in entries.values())
    report["unassignedBotDatesPending"]=sum(v[0]["source"]=="bot" and not F["MISSING"]["assigned_bot"](v[0]) and "date" in missing(v[0],v[2]) for v in entries.values())
    report["eligibleBatchRows"]=len(queue)
    report["methodRevision"]="bounded-visible-details-v3"
    report["visibleDetailsAttempts"]=0
    report["readyWaits"]=0
    report["dateOnlyBatchRows"]=sum(missing(v[0],v[2])=={"date"} for _,v in queue)
    if not queue:
        report["status"]="no-eligible-preview"
        checkpoint();return
    stop_at=time.monotonic()+seconds
    stop=False
    with sync_playwright() as pw:
        browser=pw.chromium.launch(channel="chrome",headless=True)
        try:
            for control,(k,(row,ident,known)) in [(True,x) for x in controls]+[(False,x) for x in queue]:
                if stop or report["attempted"]>=limit or time.monotonic()>=stop_at:break
                # Missing duration calibration must not block the independent
                # size/date fallback. Only duration acceptance depends on it.
                if control and report["calibrationPassed"]:continue
                needs=missing(row,known)
                if not needs:continue
                want_player=report["calibrationPassed"] and "durationMs" in needs
                context=browser.new_context(locale="en-US",timezone_id="Asia/Jerusalem",accept_downloads=False,service_workers="block")
                # Set preload to metadata as early as possible, and stop any
                # autoplay once metadata is available. Never click Download.
                context.add_init_script("""() => {
                  const tune=e=>{if(e instanceof HTMLMediaElement){e.preload='metadata';e.addEventListener('loadedmetadata',()=>e.pause(),{once:true});}};
                  const begin=()=>{document.querySelectorAll('audio,video').forEach(tune);new MutationObserver(ms=>{for(const m of ms)for(const n of m.addedNodes)if(n.nodeType===1){tune(n);n.querySelectorAll('audio,video').forEach(tune);}}).observe(document.documentElement,{childList:true,subtree:true});};
                  if(document.documentElement)begin();else document.addEventListener('DOMContentLoaded',begin,{once:true});
                }""")
                state={"metadataDenied":False,"playerDenied":False,"retry":0,"previewBytes":0,"blocked":collections.Counter(),"downloadAttempt":False,"denials":[]}
                def route_handler(route):
                    req=route.request
                    # No media buffers or player relay for date/size-only files.
                    allowed=permit(req.url,req.resource_type,req.method) if want_player else D["permitted_request"](req.url,req.resource_type,req.headers)
                    if not state["metadataDenied"] and not state["playerDenied"] and state["previewBytes"]<MAX_PREVIEW_BYTES and allowed:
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
                        # Record only response classification, never cookies,
                        # private URLs, identifiers or arbitrary response bodies.
                        state["denials"].append({"httpStatus":res.status,"host":urllib.parse.urlsplit(req.url).hostname,
                            "resourceType":req.resource_type,"retryAfterPresent":bool(retry)})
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
                                preview_size=P["ENRICH"]["drive_view_size"](html,ident[0])
                                preview_date=F["explicit_date"](html,ident)
                                # The old six-waits-per-batch cap left later files
                                # in "loading" before their controls could appear.
                                # Read only real viewer controls and give each still
                                # loading file a bounded, cancellable initial wait.
                                can_continue=lambda: not state["metadataDenied"] and not state["playerDenied"] and not state["downloadAttempt"] and time.monotonic()<stop_at
                                observed=viewer_state(D["ui_evidence"](page))
                                if observed["loading"] and not observed["unavailable"] and can_continue():
                                    report["readyWaits"]+=1
                                    until=min(stop_at,time.monotonic()+(8 if want_player else 4))
                                    while time.monotonic()<until and can_continue():
                                        page.wait_for_timeout(500)
                                        observed=viewer_state(D["ui_evidence"](page))
                                        if observed["unavailable"] or not observed["loading"] or (observed["player"] if want_player else observed["details"] or observed["more"]):break
                                views,opened=metadata_views(page,needs,preview_size,preview_date,can_continue,stop_at)
                                report["visibleDetailsAttempts"]+=int(opened)
                                rec["viewerReadyState"]=observed
                                size,date,sources,conflicts=choose_metadata(preview_size,preview_date,views)
                                needs=F["MISSING"]["missing"](row,known)
                                if "size" not in needs:size=0;sources.pop("size",None)
                                if "date" not in needs:date={};sources.pop("date",None);sources.pop("verifiedDriveModified",None)
                                raw=D["merge_visible_views"](views)
                                # Get the two independent metadata fields before
                                # opening the player. Do not start it for date-only rows.
                                player={"available":False,"notNeeded":not want_player}
                                if want_player and can_continue() and not observed["unavailable"]:
                                    player=D["player_duration"](page)
                                    if not player.get("available") and viewer_state(D["ui_evidence"](page))["player"] and can_continue():
                                        player=D["player_duration"](page,attempt_open=True)
                                    until=min(stop_at,time.monotonic()+5)
                                    while not player.get("available") and time.monotonic()<until and can_continue() and state["previewBytes"]<MAX_PREVIEW_BYTES:
                                        page.wait_for_timeout(500);player=D["player_duration"](page)
                                for frame in page.frames:
                                    try:frame.evaluate("()=>document.querySelectorAll('audio,video').forEach(e=>e.pause())")
                                    except Exception:pass
                                duration=player.get("durationMs",0)
                                precision=player.get("precisionMs",1000)
                                if not duration and want_player:duration=D["parse_duration"](raw.get("duration",""));precision=1000
                                if control and not state["metadataDenied"] and not state["playerDenied"] and not state["downloadAttempt"] and size==known.get("size") and duration and abs(duration-known.get("durationMs",0))<=1500:
                                    report["calibrationPassed"]=True
                                rec.update(player=player,sizeBytes=size,visibleFields=sorted(raw),dateVerified=bool(date),
                                    metadataFieldSources=sources,metadataConflicts=conflicts,
                                    inspectedMetadataViews=[route for route,_ in views],frames=D["ui_evidence"](page))
                                if not state["metadataDenied"] and not state["playerDenied"] and not state["downloadAttempt"] and P["identity"]({"url":page.url})==ident:
                                    updated,status=keep(k,ident,obs.get(k,{}),size,date,duration,precision,int(time.time()*1000),report["calibrationPassed"])
                                    rec["status"]=status
                                    if updated:
                                        provenance=dict(updated.get("metadataFieldSources",{}))
                                        for field,routes in sources.items():
                                            if field in updated:provenance[field]=routes
                                        if provenance:updated["metadataFieldSources"]=provenance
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
                    rec["denials"]=state["denials"][:10]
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
    if report["status"]=="batch-progress":
        report["status"]="batch-finished" if report["calibrationPassed"] else "duration-calibration-unresolved"
    report["processedBatchRows"]=sum(not v.get("control") for v in report["records"])
    report["statusCounts"]=dict(collections.Counter(v.get("status","unknown") for v in report["records"]))
    report["loadingWithoutPlayer"]=sum(not v.get("player",{}).get("available") and any(f.get("loading") for f in v.get("frames",[])) for v in report["records"])
    if report["status"]=="starting":report["status"]="no-eligible-preview"
    checkpoint()
class Tests(unittest.TestCase):
    def test_only_missing_fields_and_bot_group_priority(self):
        m=F["MISSING"]
        self.assertEqual(m["missing"]({"source":"bot","archiveMonthId":"m","dateKind":"archive-month","date":1,"dateEnd":29},{"size":10,"durationMs":200}),{"date"})
        self.assertEqual(m["missing"]({"source":"bot"},{"size":10,"durationMs":200,"date":20,"dateKind":"drive-created"}),set())
        self.assertEqual(m["missing"]({"source":"shmil","date":1,"dateKind":"source-upload","size":10,"durationMs":20},{}),set())
        self.assertLess(m["priority"]({"source":"bot","archiveMonthId":"m"},{"size":10,"durationMs":20}),m["priority"]({"source":"bot"},{"size":10,"durationMs":20}))
    def test_bot_publication_does_not_substitute_for_upload(self):
        m=F["MISSING"];row={"source":"bot","dateKind":"publication","date":123,"size":10,"durationMs":20}
        self.assertEqual(m["missing"](row,{}),{"date"})
        self.assertTrue(m["known_usable_date"](row,{}))
        self.assertFalse(m["known_drive_upload"](row,{}))
        self.assertEqual(m["missing"](row,{"date":124,"dateKind":"drive-created"}),set())
        unassigned={"source":"bot","size":10,"durationMs":20}
        evidence={"date":124,"dateKind":"drive-created"}
        self.assertFalse(m["known_usable_date"](unassigned,evidence))
        self.assertEqual(m["missing"](unassigned,evidence),set())
    def test_modified_separate(self):
        fallback=choose_metadata(0,{},[("details",{"modified":"Dec 3, 2025"})])[1]
        self.assertIn("verifiedDriveModified",fallback)
        primary=choose_metadata(0,fallback,[("details",{"created":"Dec 2, 2025"})])[1]
        self.assertEqual(primary["createdDayISO"],"2025-12-02")
        self.assertEqual(choose_metadata(0,fallback,[("details",{"modified":"Dec 1, 2025"})])[1],{})
        self.assertTrue(F["MISSING"]["known_date"]({"source":"bot"},fallback))
    def test_independent_date_slots(self):
        m=F["MISSING"]
        small=[(str(i),({"source":"shmil","size":10,"date":10,"dateKind":"publication"},("x",""),{})) for i in range(30)]
        a=("a",({"source":"bot","archiveMonthId":"month","size":10,"durationMs":20},("x",""),{}))
        b=("b",({"source":"bot","size":10,"durationMs":20},("y",""),{}))
        selected=select_batch(small+[a,b],10,m["missing"],m["assigned_bot"])
        self.assertEqual(len(selected),10)
        self.assertEqual([k for k,_ in selected if k in ("a","b")],["a","b"])
        self.assertEqual(selected[0][0],"0")
        self.assertEqual(len({k for k,_ in selected}),10)
        self.assertEqual(select_batch(small,4,m["missing"],m["assigned_bot"]),small[:4])
    def test_viewer_readiness_uses_visible_controls(self):
        self.assertEqual(viewer_state([{"host":"drive.google.com","loading":True,"labels":["Download","Sign in"]}]),
                         {"loading":True,"unavailable":False,"details":False,"more":False,"player":False})
        state=viewer_state([{"host":"drive.google.com","labels":["More actions","View details","Play audio"]}])
        self.assertTrue(state["details"] and state["more"] and state["player"])
    def test_download_vs_preview(self):
        self.assertTrue(permit("https://drive.google.com/file/d/abcdefghij/view","document","GET"))
        self.assertTrue(permit("https://content-workspacevideo-pa.googleapis.com/viewer","xhr","POST"))
        self.assertFalse(permit("https://drive.usercontent.google.com/download?id=abcdefghij","document","GET"))
        self.assertFalse(permit("https://drive.google.com/uc?id=abcdefghij","fetch","GET"))
        self.assertFalse(permit("https://www.googleapis.com/drive/v3/files/abcdefghij?alt=media","fetch","GET"))
        self.assertFalse(permit("https://accounts.google.com/signin","document","GET"))
        self.assertFalse(permit("https://drive.google.com.example.org/file/d/abcdefghij/view","document","GET"))
    def test_metadata_routes_are_interchangeable(self):
        stamp=F["date_value"]("2025-12-03")
        for views in (
            [("preview-visible",{"created":"Dec 3, 2025"}),("file-details",{"size":"12345 bytes"})],
            [("preview-visible",{"size":"12345 bytes"}),("file-details",{"created":"Dec 3, 2025"})],
            [("preview-visible",{"size":"12345 bytes","created":"Dec 3, 2025"})],
            [("file-details",{"size":"12345 bytes","created":"Dec 3, 2025"})]):
            size,date,sources,conflicts=choose_metadata(0,{},views)
            self.assertEqual(size,12345)
            self.assertEqual(date["date"],stamp["date"])
            self.assertEqual(conflicts,[])
        self.assertEqual(choose_metadata(12345,{},[("file-details",{"created":"Dec 3, 2025"})])[1]["date"],stamp["date"])
        size,date,sources,conflicts=choose_metadata(12345,stamp,[("file-details",{"size":"12346 bytes"})])
        self.assertEqual(size,0);self.assertEqual(date,stamp);self.assertEqual(conflicts,["size"])
        size,date,sources,conflicts=choose_metadata(12345,stamp,[("file-details",{"created":"Dec 4, 2025"})])
        self.assertEqual(size,12345);self.assertEqual(date,{});self.assertEqual(conflicts,["date"])
    def test_retain_only_valid_measurement(self):
        now=int(time.time()*1000)
        k=("bot","x","https://drive.google.com/file/d/abcdefghij/view","")
        ident=("abcdefghij","")
        old={"size":4000,"method":"public-drive-viewer","md5":"","checkedAt":now-1000}
        out,status=keep(k,ident,old,4000,{},192000,1000,now,True)
        self.assertEqual(out["durationMs"],192000)
        self.assertEqual(out["durationPrecisionMs"],1000)
        self.assertEqual(out["fieldEvidence"]["durationMs"],[192000,"public-drive-viewer",now])
        # Without calibration an already known size is not a new observation.
        out,status=keep(k,ident,old,4000,{},192000,1000,now,False)
        self.assertIsNone(out)
        self.assertEqual(status,"no-new-fields")
        # Independently verified missing size remains acceptable, but not duration.
        out,status=keep(k,ident,{},4000,{},192000,1000,now,False)
        self.assertEqual(status,"retained")
        self.assertEqual(out["size"],4000)
        self.assertNotIn("durationMs",out)
        self.assertIsNone(keep(k,ident,old,5000,{},192000,1000,now,True)[0])
        self.assertEqual(keep(k,ident,old,0,{},0,1000,now,True),(None,"no-new-fields"))
if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("--self-test",action="store_true");p.add_argument("--limit",type=int,default=40);p.add_argument("--seconds",type=int,default=900)
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["preview-player"])
    else:main(max(1,min(a.limit,100)),max(30,min(a.seconds,1800)))
