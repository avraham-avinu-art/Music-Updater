#!/usr/bin/env python3
"""Anonymous browser pilot of the normal public Drive UI.

No account, stored cookies, OAuth, API key, replayed private RPC, or media download.
Only ordinary visible details controls and catalogued public URLs are used.
The report contains no owner names, raw pages, browser state, or signed URLs.
"""
import argparse
import collections
import datetime
import gzip
import json
import pathlib
import re
import runpy
import time
import unittest
import urllib.parse
from zoneinfo import ZoneInfo

P=runpy.run_path("scripts/drive-metadata-pilot.py")
R=runpy.run_path("scripts/drive-metadata-rescan.py")
REC=P["REC"]
ROOT=P["ROOT"]
OUT=pathlib.Path("public-drive-details-report.json")

def public_file_url(ident):
    fid,key=ident
    return "https://drive.google.com/file/d/"+fid+"/view?"+urllib.parse.urlencode({"hl":"en",**({"resourcekey":key} if key else {})})

def public_folder_url(address):
    try:
        p=urllib.parse.urlsplit(address)
        return p.scheme=="https" and p.hostname=="drive.google.com" and p.username is None and p.password is None and p.port in (None,443) and bool(re.fullmatch(r"/(?:drive/)?(?:u/\d+/)?folders/[A-Za-z0-9_-]{10,200}/?",p.path))
    except (ValueError,TypeError):return False

def permitted_request(url,resource,headers):
    try:p=urllib.parse.urlsplit(url)
    except ValueError:return False
    host=p.hostname or ""
    if p.scheme!="https" or p.username or p.password or p.port not in (None,443):return False
    if resource in ("media","websocket","eventsource"):return False
    if "range" in {k.lower() for k in headers}:return False
    if host in ("accounts.google.com","drive.usercontent.google.com","googleusercontent.com") or host.endswith((".googlevideo.com",".googleusercontent.com")):return False
    if re.search(r"(?i)(?:^|/)(?:download|videoplayback|uc)(?:/|$)",p.path):return False
    query=urllib.parse.parse_qs(p.query)
    if "media" in query.get("alt",[]) or "download" in query.get("export",[]) or "confirm" in query:return False
    # Normal browser scripts may issue their own UI requests. We never replay
    # their payloads or use embedded keys independently.
    # Allow the normal Google UI relay, not audio or download routes.
    if host=="clients6.google.com":return resource in ("document","script","xhr","fetch")
    if host=="fonts.googleapis.com":return resource=="stylesheet"
    return host in ("drive.google.com","docs.google.com","www.googleapis.com","drive.googleapis.com","www.google.com","ssl.gstatic.com","www.gstatic.com","apis.google.com") or host.endswith(".gstatic.com")

def parse_duration(value):
    s=value.strip()
    if not re.fullmatch(r"\d{1,3}:\d{2}(?::\d{2})?",s):return 0
    parts=[int(n) for n in s.split(":")]
    if any(n>=60 for n in parts[1:]):return 0
    seconds=0
    for n in parts:seconds=seconds*60+n
    return seconds*1000 if 0<seconds<=86400 else 0

def parse_player_pair(value):
    """Only an explicit elapsed / total pair, never elapsed time alone."""
    match=re.fullmatch(r"\s*(\d{1,3}:\d{2}(?::\d{2})?)\s*/\s*(\d{1,3}:\d{2}(?::\d{2})?)\s*",value)
    if not match:return 0
    elapsed,total=match.groups()
    current=0 if re.fullmatch(r"0+:00(?::00)?",elapsed) else parse_duration(elapsed)
    if not current and not re.fullmatch(r"0+:00(?::00)?",elapsed):return 0
    duration=parse_duration(total)
    return duration if duration>0 and current<=duration else 0

def parse_size(value):
    # Do not convert a rounded MB/GB label to an invented byte count.
    matches=re.findall(r"(?<![\d.])([0-9][0-9, ]*)\s+bytes?\b",value,re.I)
    if len(matches)!=1:return 0
    return P["positive"](matches[0].replace(",","").replace(" ",""),64*1024**3)

def parse_created(value):
    text=value.strip().replace("\u202f"," ").replace("\u00a0"," ")
    for fmt in ("%b %d, %Y, %I:%M %p","%B %d, %Y, %I:%M %p","%b %d, %Y","%B %d, %Y","%m/%d/%Y","%Y-%m-%d"):
        try:
            dt=datetime.datetime.strptime(text,fmt).replace(tzinfo=ZoneInfo("Asia/Jerusalem"))
            ms=int(dt.timestamp()*1000)
            if 0<ms<=int(time.time()*1000)+300000:return ms
        except ValueError:pass
    return 0

LABELS={
    "size":r"(?i)^(?:file size|size|גודל הקובץ|נפח)$",
    "duration":r"(?i)^(?:duration|audio duration|length|משך|משך שמע|אורך)$",
    "created":r"(?i)^(?:created|date created|creation date|created on|uploaded|date uploaded|upload date|uploaded on|תאריך יצירה|נוצר|תאריך העלאה|הועלה)$"
}

def visible_values(page):
    # Read only adjacent visible text associated with an exact field label.
    # Avoid the body as a source of metadata: it may contain playback timers,
    # unrelated dates, menus, file names or rounded storage usage.
    return page.evaluate(r"""(patterns)=>{
      const out={};
      const visible=e=>!!(e.getClientRects().length&&getComputedStyle(e).visibility!=='hidden');
      const elements=Array.from(document.querySelectorAll('body *')).filter(e=>e.children.length===0&&visible(e));
      for(const [key,pattern] of Object.entries(patterns)){
        const re=new RegExp(pattern.replace('(?i)',''),'i');
        let vals=new Set();
        const add=v=>{const t=(v||'').trim();if(t&&t.length<=100&&!re.test(t))vals.add(t)};
        for(const e of elements){
          if(!re.test((e.innerText||e.textContent||'').trim()))continue;
          // Semantic label/value pairs or adjacent visible siblings. A
          // label and value in one horizontal row need not contain a newline.
          if(e.tagName==='DT'&&e.nextElementSibling?.tagName==='DD'&&visible(e.nextElementSibling))
            add(e.nextElementSibling.innerText);
          if(e.tagName==='TH'&&e.nextElementSibling?.tagName==='TD'&&visible(e.nextElementSibling))
            add(e.nextElementSibling.innerText);
          for(let p=e.parentElement,level=0;p&&level<3;p=p.parentElement,level++){
            const lines=(p.innerText||'').split('\n').map(x=>x.trim()).filter(Boolean);
            const i=lines.findIndex(s=>re.test(s));
            if(lines.length>=2&&lines.length<=4&&i>=0&&i+1<lines.length){
              add(lines[i+1]);break;
            }
            const kids=Array.from(p.children).filter(visible);
            if(kids.length===2&&re.test((kids[0].innerText||'').trim())){
              add(kids[1].innerText);break;
            }
          }
        }
        for(const e of document.querySelectorAll('[aria-label]')){
          if(!visible(e))continue;
          const label=(e.getAttribute('aria-label')||'').trim();
          const pair=label.match(/^([^:]+):\s*(.+)$/);
          if(pair&&re.test(pair[1].trim()))add(pair[2]);
        }
        if(vals.size===1)out[key]=Array.from(vals)[0];
      }
      return out;
    }""",LABELS)

def click_named(root,names):
    for name in names:
        regex=re.compile(name,re.I)
        candidates=[root.get_by_role(role,name=regex) for role in ("button","menuitem","tab","link")]
        candidates.extend([root.get_by_label(regex),root.get_by_title(regex)])
        for loc in candidates:
            try:
                visible=[loc.nth(i) for i in range(min(loc.count(),12)) if loc.nth(i).is_visible()]
                if len(visible)==1:
                    visible[0].click(timeout=2500)
                    time.sleep(.4)
                    return True
            except Exception:continue
    return False

def frame_click(page,names):
    for frame in page.frames:
        if click_named(frame,names):return True
    return False

def read_visible_fields(page):
    found=collections.defaultdict(set)
    for frame in page.frames:
        try:
            for field,value in visible_values(frame).items():found[field].add(value)
        except Exception:pass
    return {k:next(iter(v)) for k,v in found.items() if len(v)==1}

def detail_views(page, preview_size=0, preview_date=0, can_continue=lambda:True):
    """Read BOTH fields from the initial preview and each ordinary details view.
    Open the pane when either exact field is missing, not just the date.
    Keep earlier observations even if a later pane omits a field.
    """
    views=[("preview-visible",read_visible_fields(page))]
    def missing():
        return not ((preview_size or any(parse_size(v.get("size","")) for _,v in views)) and
                    (preview_date or any(parse_created(v.get("created","")) for _,v in views)))
    names=[r"^(?:View|Show|File) details$",r"^File information$",r"^Details$",r"^פרטי הקובץ$",r"^פרטים$",r"^מידע על הקובץ$"]
    if missing() and can_continue():
        if frame_click(page,names):
            page.wait_for_timeout(750)
            views.append(("file-details",read_visible_fields(page)))
    if missing() and can_continue():
        if frame_click(page,[r"^More actions$",r"^More options$",r"^More$",r"^פעולות נוספות$"]) and can_continue():
            if frame_click(page,names) and can_continue():
                page.wait_for_timeout(750)
                views.append(("file-details",read_visible_fields(page)))
                if missing() and can_continue() and frame_click(page,[r"^Details$",r"^File details$",r"^פרטים$"]):
                    page.wait_for_timeout(750)
                    views.append(("file-details",read_visible_fields(page)))
    return views

def merge_visible_views(views):
    result={}
    for field,parse in (("size",parse_size),("created",parse_created),("duration",parse_duration)):
        candidates=[v[field] for _,v in views if v.get(field)]
        verified=[(parse(v),v) for v in candidates if parse(v)]
        if field=="created":
            # Time-bearing and day-only displays of the same date agree.
            def identity(x):
                return datetime.datetime.fromtimestamp(x/1000,ZoneInfo("Asia/Jerusalem")).date()
        else:
            def identity(x):return x
        if verified:
            if len({identity(n) for n,_ in verified})==1:result[field]=verified[0][1]
        elif len(set(candidates))==1:
            result[field]=candidates[0]
    return result

def details(page):
    return merge_visible_views(detail_views(page))

def ui_evidence(page):
    # Generic labels and resource origins only, never file names or owner data.
    evidence=[]
    for frame in page.frames:
        try:
            host=urllib.parse.urlsplit(frame.url).hostname or "(local)"
            data=frame.evaluate(r"""()=>{
              const visible=e=>!!(e.getClientRects().length&&getComputedStyle(e).visibility!=='hidden');
              const list=Array.from(document.querySelectorAll('button,[role=button],[role=menuitem],[aria-label],[title],[data-tooltip]')).filter(visible);
              const generic=/^(?:view |show |hide |file |more |audio |playback )?(?:details|information|actions|options|preview|play|pause|download|open with|sign in|loading|created|uploaded|size|duration)(?: file| audio| details| information)?$/i;
              const labels=new Set();
              for(const e of list)for(const v of [e.getAttribute('aria-label'),e.getAttribute('title'),e.getAttribute('data-tooltip'),e.innerText]){
                const t=(v||'').trim();
                if(t.length<=60&&(generic.test(t)||/^(?:פרטים|פרטי הקובץ|מידע על הקובץ|פעולות נוספות|נגן|הפעל|השהה)$/i.test(t)))labels.add(t);
              }
              return {visibleControls:list.length,labels:[...labels].sort(),
                      audioElements:document.querySelectorAll('audio,video').length,
                      loading:/loading/i.test(document.body.innerText||''),
                      previewUnavailable:/preview (?:is )?(?:unavailable|not available)|couldn.t preview/i.test(document.body.innerText||'')};
            }""")
            evidence.append({"host":host,**data})
        except Exception:pass
    return evidence

def player_duration(page,attempt_open=False):
    """Read a total-time field or elapsed/total pair inside the visible player.

    Inspect the ordinary preview and its frames; do not request media or infer
    durations from byte length. HTMLMediaElement.duration is used only if the
    browser has already learned it while opening the allowed preview UI.
    """
    if attempt_open:
        # A normal Play/Preview control can initialize the player. The context
        # still blocks media, Range and download requests.
        for frame in page.frames:
            if click_named(frame,[r"^Play$",r"^Play audio$",r"^Preview$",r"^הפעל$",r"^נגן$",r"^תצוגה מקדימה$"]):
                break
        page.wait_for_timeout(1200)
    candidates=[]
    for frame in page.frames:
        try:
            values=frame.evaluate(r"""()=>{
              const visible=e=>!!(e.getClientRects().length&&getComputedStyle(e).visibility!=='hidden');
              const result={pairs:[],labels:[],media:[]};
              const label=e=>e.getAttribute('aria-label')||e.getAttribute('title')||'';
              const timeText=/^\d{1,3}:\d{2}(?::\d{2})?$/;
              const pairText=/^\d{1,3}:\d{2}(?::\d{2})?\s*\/\s*\d{1,3}:\d{2}(?::\d{2})?$/;
              const controls=Array.from(document.querySelectorAll('button,[role=button],[role=slider],input[type=range]')).filter(visible);
              for(const control of controls){
                const name=label(control);
                if(!/^(play|pause|play audio|pause audio|seek|seek bar|playback position|progress bar|נגן|הפעל|השהה|פס התקדמות)$/i.test(name))continue;
                for(let box=control.parentElement,level=0;box&&level<4;box=box.parentElement,level++){
                  if(box===document.body)break;
                  const elements=Array.from(box.querySelectorAll('*')).filter(e=>e.children.length===0&&visible(e));
                  if(elements.length>100)break;
                  const texts=elements.map(e=>(e.innerText||e.textContent||'').trim());
                  for(const v of texts)if(pairText.test(v))result.pairs.push(v);
                  for(let i=0;i+2<texts.length;i++){
                    if(timeText.test(texts[i])&&texts[i+1]==='/'&&timeText.test(texts[i+2]))
                      result.pairs.push(texts[i]+' / '+texts[i+2]);
                  }
                  for(const e of elements){
                    if(/^(?:total duration|total time|duration|משך כולל|משך השמע)$/i.test(label(e))){
                      const value=(e.innerText||e.textContent||'').trim();
                      if(timeText.test(value))result.labels.push(value);
                    }
                  }
                }
              }
              for(const e of document.querySelectorAll('audio,video')){
                if((visible(e)||e.controls)&&Number.isFinite(e.duration)&&e.duration>0&&e.duration<=86400)
                  result.media.push(Math.round(e.duration*1000));
              }
              return result;
            }""")
            for text in values["pairs"]:
                duration=parse_player_pair(text)
                if duration:candidates.append(("player-elapsed-total",duration))
            for text in values["labels"]:
                duration=parse_duration(text)
                if duration:candidates.append(("player-labelled-total",duration))
            for ms in values["media"]:
                if type(ms) is int and 0<ms<=86400000:candidates.append(("player-media-metadata",ms))
        except Exception:
            continue
    if not candidates:return {"available":False}
    times=[ms for _,ms in candidates]
    if max(times)-min(times)>1000:return {"available":False,"conflictingValues":True}
    best=next(((method,ms) for method,ms in candidates if method=="player-media-metadata"),candidates[0])
    return {"available":True,"method":best[0],"durationMs":best[1],
            "precisionMs":1 if best[0]=="player-media-metadata" else 1000}

def find_public_folder(page,row):
    candidates=[row.get(k,"") for k in ("parentFolderUrl","folderUrl","driveFolderUrl")]
    # Only follow an actual visible public folder link, not an inferred
    # parent identity or a folder discovered from a hidden/private field.
    candidates+=page.locator("a[href]").evaluate_all("(els)=>els.filter(e=>e.getClientRects().length).map(e=>e.href)")
    return next((u for u in candidates if public_folder_url(u)),None)

def classify(raw,known,preview_size=0):
    detail_size=parse_size(raw.get("size",""))
    # The public viewer's identity-checked itemJson has already been verified
    # against independent measurements. Do not turn rounded labels into bytes.
    conflict=bool(detail_size and preview_size and detail_size!=preview_size)
    size=0 if conflict else detail_size or preview_size
    duration=parse_duration(raw.get("duration",""))
    date=parse_created(raw.get("created",""))
    result={"visibleLabels":sorted(raw),"exactBytes":bool(size),"roundedSizeOnly":bool(raw.get("size") and not detail_size),
            "duration":bool(duration),"createdDay":bool(date),"sizeConflict":conflict,
            "sizeMatches":size==known["size"] if size and known.get("size") else None,
            "durationMatches":abs(duration-known["durationMs"])<=1000 if duration and known.get("durationMs") else None}
    if size:
        result.update(sizeBytes=size,sizeMethod="visible-exact-bytes" if detail_size else "identity-checked-public-viewer")
    if duration:result.update(durationMs=duration,durationPrecisionMs=1000)
    if date:
        result.update(date=date,datePrecision="day",createdDayISO=datetime.datetime.fromtimestamp(date/1000,ZoneInfo("Asia/Jerusalem")).date().isoformat())
    return result

def metadata_deadline(download_report,previous_report):
    """Separate a media-download circuit breaker from a real metadata denial.

    The old consecutive-file-quota reason came from the download path.
    Keep all explicit server rate limits, Retry-After, and unknown pauses.
    Never open a media URL during this public metadata probe.
    """
    download_until=int(download_report.get("retry_at_ms",{}).get("drive",0))
    reason=download_report.get("paused_families",{}).get("drive","")
    if reason=="consecutive-file-quota":
        download_until=0
    return max(download_until,int(previous_report.get("metadataRetryAt",0)))

def main(limit,date_size_only=False):
    from playwright.sync_api import sync_playwright
    snapshot=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))
    inventory=REC["load_gzip"]((ROOT/REC["NAME"]).read_bytes())
    entries=R["catalog_entries"](snapshot,inventory)
    report={"mode":"anonymous-public-browser","accountRequired":False,"metadataOnly":True,
            "targetIdentities":dict(collections.Counter(row["source"] for row,_,_ in entries.values())),
            "samples":[],"status":"testing","blockedMediaRequests":0,"dateSizeOnly":date_size_only}
    prior=json.loads(pathlib.Path("fresh-scan-report.json").read_text())
    previous=json.loads(OUT.read_text()) if OUT.is_file() else {}
    full_report=pathlib.Path("public-drive-catalog-report.json")
    full=json.loads(full_report.read_text()) if full_report.is_file() else {}
    deadline=max(metadata_deadline(prior,previous),int(full.get("metadataRetryAt",0)))
    report["downloadPauseReason"]=prior.get("paused_families",{}).get("drive","")
    report["downloadRetryAt"]=int(prior.get("retry_at_ms",{}).get("drive",0))
    report["metadataRetryAt"]=deadline
    if int(time.time()*1000)<deadline:
        report.update(status="metadata_provider_cooldown",retryAt=deadline)
    else:
        # Small validation sample across the existing sources, prioritizing the
        # smaller catalogs. No full Bot scan until the details method is proven.
        sample=[]
        for source in ("news","nigun","shmil","bot"):
            group=[x for x in entries.values() if x[0]["source"]==source]
            known=[x for x in group if x[2].get("size") and x[2].get("durationMs")]
            missing=[x for x in group if not(x[2].get("size") and x[2].get("durationMs"))]
            sample+=known[:1]+missing[:1]
        with sync_playwright() as pw:
            browser=pw.chromium.launch(channel="chrome",headless=True,args=["--no-sandbox","--disable-dev-shm-usage"])
            context=browser.new_context(locale="en-US",timezone_id="Asia/Jerusalem",accept_downloads=False,service_workers="block")
            state={"stop":False}
            blocked=collections.Counter()
            def route_handler(route):
                request=route.request
                if permitted_request(request.url,request.resource_type,request.headers):route.continue_()
                else:
                    if request.resource_type=="media" or "range" in request.headers or "download" in request.url:report["blockedMediaRequests"]+=1
                    blocked[(urllib.parse.urlsplit(request.url).hostname or "(local)",request.resource_type)]+=1
                    route.abort()
            context.route("**/*",route_handler)
            def response_handler(response):
                if response.status==429 or (response.status==403 and response.request.resource_type=="document") or (response.status>=400 and response.headers.get("retry-after")):
                    state["stop"]=True
                    report["providerStatus"]=response.status
                    report["metadataRetryAt"]=max(report["metadataRetryAt"],R["retry_deadline"](response.headers.get("retry-after"),int(time.time()*1000),3600))
            context.on("response",response_handler)
            for row,ident,known in sample[:limit]:
                if state["stop"]:break
                rec={"source":row["source"],"catalogId":row["id"],"driveFileId":ident[0],"revision":row.get("revision",""),
                     "observedAt":int(time.time()*1000),"knownSize":bool(known.get("size")),"knownDuration":bool(known.get("durationMs"))}
                report["samples"].append(rec)
                page=context.new_page()
                try:
                    url=public_file_url(ident)
                    res=page.goto(url,wait_until="domcontentloaded",timeout=20000)
                    rec["httpStatus"]=res.status if res else 0
                    try:page.wait_for_load_state("load",timeout=8000)
                    except Exception:pass
                    page.wait_for_timeout(2500)
                    if state["stop"]:rec["status"]="provider_blocked";break
                    # A quota/access denial in the actual preview remains a denial.
                    # Do not navigate to another route to avoid it.
                    visible=page.locator("body").inner_text(timeout=4000)
                    if re.search(r"too many users have viewed or downloaded|download quota exceeded|rate limit exceeded|too many requests|you need access|request access|access denied|unusual traffic|verify (?:that )?you are human",visible,re.I):
                        rec["status"]="preview_access_or_quota_denial"
                        state["stop"]=True
                        report["metadataRetryAt"]=max(report["metadataRetryAt"],int(time.time()*1000)+6*3600000)
                        break
                    if urllib.parse.urlsplit(page.url).hostname!="drive.google.com" or P["identity"]({"url":page.url})!=ident:
                        rec["status"]="viewer_identity_mismatch";continue
                    preview_size=0
                    if res and res.status==200 and res.headers.get("content-type","").lower().startswith("text/html"):
                        # Reuse the already received navigation document; do not
                        # issue another request or touch any audio response.
                        try:
                            body=res.body()
                            if len(body)<=P["LIMIT"]:
                                preview_size=P["ENRICH"]["drive_view_size"](body,ident[0])
                        except Exception:pass
                    rec["uiFrames"]=ui_evidence(page)
                    player={"available":False,"deferred":True} if date_size_only else player_duration(page)
                    raw=details(page)
                    if not date_size_only and not parse_duration(raw.get("duration","")) and not player.get("available") and not state["stop"]:
                        # Initialize the ordinary preview player once, without
                        # permitting media transfers.
                        player=player_duration(page,attempt_open=True)
                    rec["playerView"]=player
                    if player.get("available") and known.get("durationMs"):
                        rec["playerView"]["durationMatches"]=abs(player["durationMs"]-known["durationMs"])<=1000
                    if player.get("available") and parse_duration(raw.get("duration","")):
                        rec["playerView"]["detailsAgree"]=abs(player["durationMs"]-parse_duration(raw["duration"]))<=1000
                    rec["fileView"]=classify(raw,known,preview_size)
                    rec["afterDetailsFrames"]=ui_evidence(page)
                    if not parse_created(raw.get("created","")) and not state["stop"]:
                        folder=find_public_folder(page,row)
                        if folder:
                            rec["publicFolderLinked"]=True
                            page.goto(folder,wait_until="domcontentloaded",timeout=20000)
                            page.wait_for_timeout(2000)
                            # Select a single row with the exact catalogued file
                            # identity. Never use a partial title match.
                            fid=ident[0]
                            match=page.locator("[data-id='"+fid+"']")
                            if match.count()==1 and match.is_visible():
                                match.click(timeout=4000)
                                rec["folderView"]=classify(details(page),known)
                            else:rec["folderStatus"]="exact_file_not_visible"
                        else:rec["publicFolderLinked"]=False
                    rec["status"]="metadata_observed" if raw or preview_size or player.get("available") or rec.get("folderView",{}).get("visibleLabels") else "details_not_exposed"
                except Exception as exc:
                    rec["status"]="browser_error";rec["errorType"]=type(exc).__name__
                finally:page.close()
                time.sleep(3)
            browser.close()
            report["blockedResourceKinds"]=[{"host":h,"kind":k,"count":n} for (h,k),n in blocked.most_common(25)]
            report["status"]="provider_blocked" if state["stop"] else "pilot_finished"
    OUT.write_text(json.dumps(report,indent=2,sort_keys=True)+"\n")
    print(json.dumps(report,sort_keys=True))

class Tests(unittest.TestCase):
    def test_download_and_metadata_limits_are_distinct(self):
        report={"retry_at_ms":{"drive":5000},"paused_families":{"drive":"consecutive-file-quota"}}
        self.assertEqual(metadata_deadline(report,{}),0)
        self.assertEqual(metadata_deadline(report,{"metadataRetryAt":6000}),6000)
        report["paused_families"]["drive"]="provider-rate-limit"
        self.assertEqual(metadata_deadline(report,{}),5000)
        report["paused_families"]["drive"]="provider-retry-after"
        self.assertEqual(metadata_deadline(report,{"metadataRetryAt":6000}),6000)
        report["paused_families"]["drive"]="unknown-restriction"
        self.assertEqual(metadata_deadline(report,{}),5000)
    def test_no_media(self):
        for url in ("https://drive.google.com/uc?id=abc","https://drive.usercontent.google.com/download?id=abc","https://www.googleapis.com/drive/v3/files/abc?alt=media","https://x.googlevideo.com/videoplayback","https://accounts.google.com/signin"):
            self.assertFalse(permitted_request(url,"fetch",{}))
        self.assertFalse(permitted_request("https://drive.google.com/file/d/abcdefghij/view","media",{}))
        self.assertFalse(permitted_request("https://drive.google.com/file/d/abcdefghij/view","fetch",{"Range":"bytes=0-10"}))
        self.assertTrue(permitted_request("https://drive.google.com/file/d/abcdefghij/view","document",{}))
        self.assertTrue(permitted_request("https://clients6.google.com/","document",{}))
        self.assertFalse(permitted_request("https://clients6.google.com/download","document",{}))
        self.assertFalse(permitted_request("https://clients6.google.com/","media",{}))
    def test_fields(self):
        self.assertEqual(parse_size("3 MB"),0)
        self.assertEqual(parse_size("3 MB (3,145,728 bytes)"),3145728)
        self.assertEqual(parse_duration("3:18"),198000)
        self.assertEqual(parse_duration("3:99"),0)
        self.assertGreater(parse_created("Dec 3, 2025"),0)
        self.assertEqual(parse_created("unknown"),0)
    def test_exact_size_and_day_evidence(self):
        measured=classify({"size":"3 MB","created":"Dec 3, 2025"},{"size":3145728},3145728)
        self.assertEqual(measured["sizeBytes"],3145728)
        self.assertTrue(measured["roundedSizeOnly"])
        self.assertTrue(measured["sizeMatches"])
        self.assertEqual(measured["createdDayISO"],"2025-12-03")
        self.assertEqual(measured["datePrecision"],"day")
        conflict=classify({"size":"12345 bytes"},{},12346)
        self.assertTrue(conflict["sizeConflict"])
        self.assertNotIn("sizeBytes",conflict)
    def test_player_total_not_elapsed(self):
        self.assertEqual(parse_player_pair("0:00 / 3:18"),198000)
        self.assertEqual(parse_player_pair("1:09 / 3:18"),198000)
        self.assertEqual(parse_player_pair("00:00 / 1:02:03"),3723000)
        for value in ("3:18","1:59 / 1:00","0:00 / 0:00","9:99 / 3:18","3:18 of 4:12","0:00 / 3:18 other"):
            self.assertEqual(parse_player_pair(value),0)
    def test_both_fields_independently_trigger_details_and_keep_preview(self):
        from unittest.mock import Mock,patch
        page=Mock()
        for first,second in (
            ({"created":"Dec 3, 2025"},{"size":"3,145,728 bytes"}),
            ({"size":"3,145,728 bytes"},{"created":"Dec 3, 2025"})):
            with patch(__name__+".read_visible_fields",side_effect=[first,second]),patch(__name__+".frame_click",return_value=True) as click:
                self.assertEqual(merge_visible_views(detail_views(page)),{"size":"3,145,728 bytes","created":"Dec 3, 2025"})
                click.assert_called_once()
        with patch(__name__+".read_visible_fields",return_value={"size":"3,145,728 bytes","created":"Dec 3, 2025"}),patch(__name__+".frame_click") as click:
            self.assertEqual(len(detail_views(page)),1)
            click.assert_not_called()
        with patch(__name__+".read_visible_fields",return_value={}),patch(__name__+".frame_click") as click:
            self.assertEqual(len(detail_views(page,can_continue=lambda:False)),1)
            click.assert_not_called()
    def test_independent_conflict(self):
        views=[("preview-visible",{"size":"12345 bytes","created":"Dec 3, 2025"}),
               ("file-details",{"size":"12346 bytes","created":"2025-12-03"})]
        self.assertEqual(merge_visible_views(views),{"created":"Dec 3, 2025"})
    def test_public_folder(self):
        self.assertTrue(public_folder_url("https://drive.google.com/drive/folders/abcdefghij"))
        self.assertFalse(public_folder_url("https://drive.google.com.evil.test/drive/folders/abcdefghij"))

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--limit",type=int,default=6)
    p.add_argument("--date-size-only",action="store_true")
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["public-drive-details"])
    else:main(max(1,min(8,a.limit)),a.date_size_only)
