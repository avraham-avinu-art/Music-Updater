#!/usr/bin/env python3
"""Inspect actual published public folder links; never infer a parent folder.

This route uses the regular Drive list/details UI, not an audio viewer, API
credential, replayed internal request or media URL. It is a bounded pilot.
"""
import argparse,collections,gzip,hashlib,json,pathlib,re,runpy,sqlite3,tempfile,time,unittest,urllib.parse,zipfile
from bs4 import BeautifulSoup,SoupStrainer
UI=runpy.run_path("scripts/public-drive-details.py")
P,R,REC,ROOT=UI["P"],UI["R"],UI["REC"],UI["ROOT"]
OUT=pathlib.Path("public-drive-folder-report.json")

def folder_url(url):
    if not isinstance(url,str) or not UI["public_folder_url"](url):return ""
    p=urllib.parse.urlsplit(url)
    if p.fragment:return ""
    q=urllib.parse.parse_qs(p.query)
    keys=q.get("resourcekey",[])
    if len(keys)>1 or keys and not re.fullmatch(r"[A-Za-z0-9_-]{1,200}",keys[0]):return ""
    # Keep the public resource key only, not account selectors or analytics.
    fid=p.path.rstrip("/").rsplit("/",1)[-1]
    return "https://drive.google.com/drive/folders/"+fid+("?"+urllib.parse.urlencode({"resourcekey":keys[0]}) if keys else "")

def links(html):
    soup=BeautifulSoup(html,"html.parser",parse_only=SoupStrainer("a",href=True))
    return {u for a in soup.find_all("a") if (u:=folder_url(a.get("href","")))}

def published_folders(snapshot):
    out=collections.defaultdict(set)
    for row in snapshot["items"]:
        for field in ("parentFolderUrl","folderUrl","driveFolderUrl"):
            u=folder_url(row.get(field))
            if u:out[u].add("catalog-"+row["source"])
    archive=ROOT/"historical-20261203.zip"
    if archive.is_file():
        with zipfile.ZipFile(archive) as z:
            for item in z.infolist():
                if item.is_dir() or item.file_size>16*1024*1024:continue
                for u in links(z.read(item)):
                    out[u].add("retained-public-archive")
    index=ROOT/"history-index-20261203.db.gz"
    if index.is_file():
        with tempfile.TemporaryDirectory() as td:
            db=pathlib.Path(td,"history.db")
            with gzip.open(index) as stream:
                raw=stream.read(64*1024*1024+1)
                if len(raw)>64*1024*1024:raise ValueError("Historical metadata index too large")
                db.write_bytes(raw)
            with sqlite3.connect(db) as con:
                for source,payload in con.execute("select source,payload from records"):
                    if source not in ("news","nigun","shmil","bot") or not isinstance(payload,str):continue
                    if "drive.google.com" not in payload or "folders" not in payload:continue
                    for u in links(payload):out[u].add("retained-"+source)
    return {u:sorted(v) for u,v in out.items()}

def selected_ids(page,known):
    # Look only at actually displayed list rows containing a catalogued file ID.
    result=[]
    for frame in page.frames:
        try:
            values=frame.locator("[data-id]").evaluate_all("""(nodes)=>nodes.filter(e=>e.getClientRects().length&&
              (e.getAttribute('role')==='row'||e.hasAttribute('aria-selected'))).map(e=>e.getAttribute('data-id'))""")
            for fid in values:
                if fid in known and fid not in result:result.append(fid)
        except Exception:continue
    return result

def select_exact(page,fid):
    for frame in page.frames:
        loc=frame.locator("[data-id='"+fid+"'][aria-selected], [role=row][data-id='"+fid+"']")
        try:
            visible=[loc.nth(i) for i in range(min(loc.count(),20)) if loc.nth(i).is_visible()]
            if len(visible)!=1:continue
            row=visible[0];row.click(timeout=4000)
            if row.get_attribute("aria-selected")!="true":continue
            return frame,row
        except Exception:continue
    return None,None

def folder_key(url):
    return hashlib.sha256(url.encode("utf-8")).hexdigest()


def folder_queue(folders,attempted,limit=3):
    return [u for u in sorted(folders) if folder_key(u) not in attempted][:limit]


def main():
    snapshot=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))
    inventory=REC["load_gzip"]((ROOT/REC["NAME"]).read_bytes())
    entries=R["catalog_entries"](snapshot,inventory)
    folders=published_folders(snapshot)
    report={"status":"no-published-folder" if not folders else "found-published-folders",
            "folderCount":len(folders),"sourceEvidence":dict(collections.Counter(s for v in folders.values() for s in v)),
            "samples":[],"records":[],"mediaRequests":0,"accountRequired":False,"metadataRetryAt":0}
    previous=json.loads(OUT.read_text()) if OUT.is_file() else {}
    valid_keys={folder_key(u) for u in folders}
    attempted=set(previous.get("attemptedFolderKeys",[])) & valid_keys
    pending=folder_queue(folders,attempted)
    # Keep verified evidence even if a later provider cooldown interrupts a run.
    report["records"]=[r for r in previous.get("records",[]) if REC["key"](r) in entries]
    prior=json.loads(pathlib.Path("fresh-scan-report.json").read_text())
    full=pathlib.Path("public-drive-catalog-report.json")
    full_report=json.loads(full.read_text()) if full.is_file() else {}
    deadline=max(UI["metadata_deadline"](prior,previous),int(full_report.get("metadataRetryAt",0)))
    report["metadataRetryAt"]=deadline
    if folders and int(time.time()*1000)<deadline:report["status"]="metadata-provider-cooldown"
    elif folders and not pending:report["status"]="folder-pass-reviewed"
    elif pending:
        from playwright.sync_api import sync_playwright
        byid=collections.defaultdict(list)
        for k,(row,ident,old) in entries.items():byid[ident[0]].append((k,row,ident,old))
        stop={"yes":False}
        with sync_playwright() as pw:
            browser=pw.chromium.launch(channel="chrome",headless=True,args=["--no-sandbox","--disable-dev-shm-usage"])
            ctx=browser.new_context(locale="en-US",timezone_id="Asia/Jerusalem",accept_downloads=False,service_workers="block")
            def route(r):
                if UI["permitted_request"](r.request.url,r.request.resource_type,r.request.headers):r.continue_()
                else:r.abort()
            ctx.route("**/*",route)
            def response(r):
                if r.status==429 or r.status in (401,403) and r.request.resource_type=="document" or r.status>=400 and r.headers.get("retry-after"):
                    stop["yes"]=True
                    report["metadataStatus"]=r.status
                    report["metadataRetryAt"]=R["retry_deadline"](r.headers.get("retry-after"),int(time.time()*1000),3600)
            ctx.on("response",response)
            for folder in pending:
                if stop["yes"]:break
                page=ctx.new_page()
                sample={"folderKey":folder_key(folder),"sourceEvidence":folders[folder],"matchedVisible":0,"verified":0}
                report["samples"].append(sample)
                try:
                    res=page.goto(folder,wait_until="domcontentloaded",timeout=20000)
                    sample["httpStatus"]=res.status if res else 0
                    page.wait_for_timeout(2500)
                    if stop["yes"]:break
                    if folder_url(page.url)!=folder:sample["status"]="folder-identity-mismatch";continue
                    visible=page.locator("body").inner_text(timeout=5000)
                    if re.search(r"you need access|request access|access denied|too many requests|unusual traffic|verify (?:that )?you are human",visible,re.I):
                        stop["yes"]=True;sample["status"]="access-denied"
                        report["metadataRetryAt"]=int(time.time()*1000)+6*3600000;break
                    matches=selected_ids(page,byid)
                    sample["matchedVisible"]=len(matches)
                    for fid in matches[:3]:
                        if stop["yes"]:break
                        frame,row=select_exact(page,fid)
                        if row is None:continue
                        # Google's documented details-pane shortcuts. No Play or
                        # download actions. Verify selection again after reading.
                        UI["frame_click"](page,[r"^(?:View|Show|File) details$",r"^File information$"])
                        if not UI["parse_created"](UI["visible_values"](frame).get("created","")):
                            page.keyboard.press("Alt+g");page.keyboard.press("d")
                        raw=UI["details"](page)
                        if not row.is_visible() or row.get_attribute("aria-selected")!="true":continue
                        for k,catalog,ident,old in byid[fid]:
                            fields=UI["classify"](raw,old)
                            if not(fields.get("date") or fields.get("sizeBytes")) or fields.get("sizeConflict"):continue
                            record=dict(zip(("source","id","url","revision"),k),driveFileId=fid,resourceKey=ident[1],
                                        selected=True,checkedAt=int(time.time()*1000),method="public-folder-details")
                            if fields.get("date"):record.update(date=fields["date"],datePrecision=fields["datePrecision"])
                            if fields.get("sizeBytes"):record["size"]=fields["sizeBytes"]
                            report["records"].append(record);sample["verified"]+=1
                        time.sleep(2)
                    sample["status"]="details-observed" if sample["verified"] else "no-exact-visible-details"
                    if not stop["yes"]:attempted.add(folder_key(folder))
                except Exception as exc:
                    sample["status"]="browser-error";sample["errorType"]=type(exc).__name__
                finally:page.close()
                time.sleep(3)
            browser.close()
        report["status"]="metadata-provider-denied" if stop["yes"] else "pilot-finished"
    report["attemptedFolderKeys"]=sorted(attempted)
    report["reviewedFolders"]=len(attempted)
    report["unreviewedFolders"]=len(valid_keys-attempted)
    # Deduplicate retained evidence by identity, with newest exact observation.
    # Keep differing size/date observations so the full scanner can reject conflicts.
    distinct={}
    for record in report["records"]:
        key=(REC["key"](record),record.get("size",0),record.get("date",0))
        if key not in distinct or record.get("checkedAt",0)>distinct[key].get("checkedAt",0):distinct[key]=record
    report["records"]=list(distinct.values())
    OUT.write_text(json.dumps(report,ensure_ascii=False,indent=2,sort_keys=True)+"\n")
    # Report only coverage, not folder links or owners.
    print("FOLDER_PILOT",json.dumps({k:v for k,v in report.items() if k!="records"},sort_keys=True),flush=True)
    print("FOLDER_VERIFIED_RECORDS",len(report["records"]))

class Tests(unittest.TestCase):
    def test_folder_queue_continues_after_previous_batch(self):
        folders=["https://drive.google.com/drive/folders/abc"+str(i) for i in range(7)]
        first=folder_queue(folders,set())
        self.assertEqual(first,folders[:3])
        done={folder_key(u) for u in first}
        self.assertEqual(folder_queue(folders,done),folders[3:6])
        self.assertEqual(folder_queue(folders,{folder_key(u) for u in folders}),[])
    def test_published_only(self):
        valid="https://drive.google.com/drive/folders/abcdefghij?resourcekey=0-abc&usp=sharing"
        self.assertEqual(folder_url(valid),"https://drive.google.com/drive/folders/abcdefghij?resourcekey=0-abc")
        self.assertEqual(folder_url("https://drive.google.com.evil.test/drive/folders/abcdefghij"),"")
        self.assertEqual(folder_url("https://drive.google.com/file/d/abcdefghij/view"),"")
        self.assertEqual(links('<a href="'+valid.replace("&","&amp;")+'">Public folder</a><script>var a="https://drive.google.com/drive/folders/hiddenid123";</script>'),{folder_url(valid)})

if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("--self-test",action="store_true");a=p.parse_args()
    if a.self_test:unittest.main(argv=["public-drive-folder"])
    else:main()
