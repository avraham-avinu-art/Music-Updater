#!/usr/bin/env python3
"""Read-only public frontend evidence for known same-byte Bot pairs.
No sign-in, media playback, download clicks, external redirects, or bypass.
A missing DOM identity is not proof that a source record is hidden.
"""
import importlib.util
import json
import pathlib
import re
import shutil
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

ROOT=pathlib.Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location("identity",ROOT/"audit-bot-source-identity.py")
identity=importlib.util.module_from_spec(spec)
spec.loader.exec_module(identity)
BASE=identity.BASE

def source_excerpt(raw):
    # Report source-level data flow; do not infer a hidden/backup flag from names.
    # Bounded contexts are sufficient to locate feed selection, filtering and paging.
    text=raw.decode("utf-8","replace")
    pat=re.compile(r"all_songs\.json|new_songs\.json|\.filter\s*\(|\.find\s*\(|new Set\s*\(|driveId|\.slice\s*\(|searchInput|renderResults|displayResults|pagination|duplicate|backup",re.I)
    hits=[]
    for match in pat.finditer(text):
        start=max(0,match.start()-100);end=min(len(text),match.end()+150)
        excerpt=" ".join(text[start:end].split())
        if not hits or excerpt!=hits[-1]["context"]:
            hits.append({"match":match.group(0),"offset":match.start(),"context":excerpt})
        if len(hits)>=60:break
    return hits

def main():
    out=pathlib.Path(sys.argv[1])
    report={"policy":"Public source only, no media; absence in one viewport is inconclusive",
            "frontendCheck":"not established","queries":[],"requests":0}
    try:
        all_rows,all_keys,_=identity.feed("assets/data/all_songs.json")
        new_rows,new_keys,_=identity.feed("assets/data/new_songs.json")
        raw=identity.get(BASE+"assets/js/song-search.js",3*1024*1024)
        report["scriptDataFlow"]=source_excerpt(raw)
        pairs=[]
        for pair in identity.PAIRS:
            members=[]
            for serial in pair:
                rows=all_keys.get(str(serial),[]) or new_keys.get(str(serial),[])
                if len(rows)!=1:break
                row=rows[0]
                members.append({"serial":serial,"driveId":row["driveId"],
                                "name":str(row["name"]).strip(),"allFeed":bool(all_keys.get(str(serial)))})
            if len(members)!=2:continue
            # Prefer matching titles (one query can display both) and explicit copy marker.
            first,second=members
            title=min((first["name"],second["name"]),key=len)
            if not title:continue
            pairs.append((members,title))
        # All 34 known byte-identical pairs, not just the previous pilot.
        # Use the already-loaded UI; network requests remain strictly bounded.
        # Repeat the original known-positive pair first. Do not classify
        # negative results if the ordinary public search is not functioning.
        # The compact index audit separately covers every pair. A bounded
        # rendered UI sample validates the new serial-based DOM representation.
        both=[p for p in pairs if all(m["allFeed"] for m in p[0])]
        mixed=[p for p in pairs if sum(m["allFeed"] for m in p[0])==1]
        chosen=both[:2]+mixed[:2]
        explicit=next((p for p in pairs if any(m["serial"]==5741 for m in p[0])),None)
        if explicit and explicit not in chosen:chosen.append(explicit)
        report["candidatePairs"]=len(identity.PAIRS)
        report["eligiblePairs"]=len(chosen)
        with sync_playwright() as pw:
            chrome=shutil.which("google-chrome") or shutil.which("chromium")
            if not chrome:raise RuntimeError("No installed Chromium browser")
            browser=pw.chromium.launch(executable_path=chrome,headless=True)
            page=browser.new_page(locale="he-IL")
            denied=[];requests=[];responses=[];blocked=[]
            def route(route):
                req=route.request;url=urlsplit(req.url)
                # Only public same-origin resources needed for ordinary search UI.
                if (not identity.same_origin(req.url) or req.method!="GET"
                        or req.resource_type not in ("document","script","stylesheet","xhr","fetch")
                        or len(requests)>=40 or denied):
                    if identity.same_origin(req.url) and req.resource_type in ("document","script","stylesheet","xhr","fetch"):
                        blocked.append({"path":url.path,"reason":"bounded-or-method"})
                    route.abort();return
                requests.append(url.path)
                route.continue_()
            def response(resp):
                if identity.same_origin(resp.url):
                    responses.append({"path":urlsplit(resp.url).path,"status":resp.status})
                if identity.same_origin(resp.url) and (resp.status in (401,403,429,503) or resp.headers.get("retry-after")):
                    denied.append({"path":urlsplit(resp.url).path,"status":resp.status})
            page.route("**/*",route);page.on("response",response)
            # The actual new public results route was observed in prior
            # navigation; search its controls instead of home autocomplete.
            page.goto(BASE+"search/",wait_until="domcontentloaded",timeout=30000)
            try:page.wait_for_load_state("load",timeout=12000)
            except Exception:pass
            page.wait_for_timeout(2500)
            if denied:raise RuntimeError("Provider response stopped the frontend audit")
            inputs=page.locator("input[type=search],input[type=text],input:not([type])")
            candidates=[]
            for i in range(min(inputs.count(),30)):
                el=inputs.nth(i)
                if not el.is_visible() or not el.is_enabled():continue
                attrs=" ".join(str(el.get_attribute(k) or "") for k in ("id","name","placeholder","aria-label"))
                if re.search(r"search|חיפוש|חפש",attrs,re.I):candidates.append(i)
            report["visibleSearchInputs"]=len(candidates)
            if len(candidates)!=1:
                report["inputDiagnostics"]=[{"id":inputs.nth(i).get_attribute("id"),"name":inputs.nth(i).get_attribute("name"),"type":inputs.nth(i).get_attribute("type")} for i in candidates]
                raise RuntimeError("Unique visible results search input not established")
            inp=inputs.nth(candidates[0])
            control_ok=False
            for index,(members,title) in enumerate(chosen):
                if denied or blocked:break
                ids=[m["driveId"] for m in members]
                queries=list(dict.fromkeys([title]+[m["name"] for m in members if m["name"]]+[str(m["serial"]) for m in members]))
                sightings=set();legacy_sightings=set()
                outcomes=[]
                for query in queries:
                    if denied or blocked:break
                    inp.fill(query);inp.press("Enter");page.wait_for_timeout(2200)
                    if denied:break
                    def inspect():
                        return page.evaluate("""members => {
                          const strict=[],legacy=[],tokenOnly=[],serialMatches=[],visibleCount={value:0};
                          const visible=e=>{const r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden'&&e.getClientRects().length>0};
                          const exact=(a,id)=>a.split(/[^A-Za-z0-9_-]+/).includes(id);
                          const norm=s=>String(s||'').normalize('NFKC').replace(/[_\\s]+/g,' ').trim().toLowerCase();
                          for(const e of document.querySelectorAll('a[href],button,[onclick],[data-drive-id],[data-id],[data-song-id],[data-serial],[data-song-serial]')){
                            if(!visible(e)||e.closest('script,style,template'))continue;
                            visibleCount.value++;
                            const a=Array.from(e.attributes).map(x=>x.value).join(' ');
                            let decoded=a;
                            try{decoded=decodeURIComponent(a)}catch(error){}
                            for(const m of members){
                              const id=m.driveId,serial=String(m.serial),name=norm(m.name);
                              if(a.includes(id)||decoded.includes(id))legacy.push(id);
                              if(exact(a,id)||exact(decoded,id)){
                                tokenOnly.push(id);
                                if(!e.checkVisibility||e.checkVisibility({checkOpacity:true,checkVisibilityCSS:true}))strict.push(id);
                              }
                              // The new index exposes serial rather than Drive ID.
                              // Require exact serial in a public result link or an
                              // explicit serial attribute AND matching rendered title
                              // on that same control or small enclosing result card.
                              if(!name)continue;
                              const serialAttr=['data-serial','data-song-serial','data-song-id'].some(k=>e.getAttribute(k)===serial);
                              let serialLink=false;
                              if(e.tagName==='A')try{
                                const u=new URL(e.getAttribute('href'),location.href);
                                if(u.origin===location.origin){
                                  serialLink=u.pathname.split('/').includes(serial)||
                                    ['serial','song','songId','id'].some(k=>u.searchParams.get(k)===serial);
                                }
                              }catch(error){}
                              if(!serialAttr&&!serialLink)continue;
                              let node=e;
                              for(let i=0;i<4&&node&&node!==document.body;i++,node=node.parentElement){
                                const text=norm(node.innerText||node.getAttribute('aria-label')||'');
                                if(text.length>Math.max(500,name.length*3))break;
                                if(text.includes(name)){serialMatches.push(serial);strict.push(id);break;}
                              }
                            }
                          }
                          return {strict:[...new Set(strict)],legacy:[...new Set(legacy)],tokens:[...new Set(tokenOnly)],
                                  serials:[...new Set(serialMatches)],visibleControls:visibleCount.value,bodyLength:document.body.innerText.length};
                        }""",members)
                    observed=inspect()
                    # Initial feed download may complete after the first query.
                    if index==0 and not observed["strict"]:
                        page.wait_for_timeout(3500)
                        if not denied:observed=inspect()
                    sightings.update(observed["strict"]);legacy_sightings.update(observed["legacy"])
                    outcomes.append({"matchedSerials":[m["serial"] for m in members if m["driveId"] in observed["strict"]],
                                     "legacyMatchedSerials":[m["serial"] for m in members if m["driveId"] in observed["legacy"]],
                                     "tokenMatchedSerials":[m["serial"] for m in members if m["driveId"] in observed["tokens"]],
                                     "serialLinkMatches":observed["serials"],
                                     "visibleControls":observed["visibleControls"],"bodyLength":observed["bodyLength"],
                                     "inputMatches":inp.input_value()==query,
                                     "bothInSameResult":len(observed["strict"])==2})
                    if len(sightings)==2:break
                report["queries"].append({"serials":[m["serial"] for m in members],
                    "allFeedMembership":[m["allFeed"] for m in members],
                    "exactVisibleIds":[m["serial"] for m in members if m["driveId"] in sightings],
                    "legacyVisibleIds":[m["serial"] for m in members if m["driveId"] in legacy_sightings],
                    "bothExactVisible":len(sightings)==2,
                    "bothInSameResult":any(o["bothInSameResult"] for o in outcomes),
                    "queryOutcomes":outcomes,
                    "absenceConclusion":"none; result cap, paging or non-DOM handlers may explain absence"})
                if index==0:
                    control_ok=len(sightings)==2
                    report["positiveControl"]={"passed":control_ok,"legacyBoth":len(legacy_sightings)==2,"usesSerialOrExactDriveEvidence":True}
                    if not control_ok:break
            report["responseEvidence"]=responses
            report["blockedRequests"]=blocked
            report["summary"]={"pairsTested":len(report["queries"]),
                "bothVisible":sum(q["bothExactVisible"] for q in report["queries"]),
                "bothInSameResult":sum(q["bothInSameResult"] for q in report["queries"]),
                "oneVisible":sum(len(q["exactVisibleIds"])==1 for q in report["queries"]),
                "neitherVisible":sum(not q["exactVisibleIds"] for q in report["queries"])}
            report["requests"]=len(requests)
            report["denied"]=denied
            report["frontendCheck"]="inconclusive-positive-control-failed" if not control_ok else "partial" if denied or blocked else "observed visible DOM identities; missing identities remain inconclusive"
            browser.close()
    except Exception as exc:
        report["stopped"]={"type":type(exc).__name__,"message":str(exc)[:250]}
    out.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps({k:v for k,v in report.items() if k!="scriptDataFlow"},ensure_ascii=False,indent=2))
    if report.get("stopped") or not report.get("positiveControl",{}).get("passed"):sys.exit(2)
if __name__=="__main__":main()
