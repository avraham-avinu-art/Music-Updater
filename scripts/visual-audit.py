#!/usr/bin/env python3
"""Visual audit of production HTML/CSS/JS. Fixtures do not access any real media or accounts."""
import json, os, pathlib, shutil, subprocess, tempfile, importlib.util, sys
from playwright.sync_api import sync_playwright
from PIL import Image,ImageDraw
ROOT=pathlib.Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location("layout_test",ROOT/"scripts/test-ui-layout.py")
layout=importlib.util.module_from_spec(spec); spec.loader.exec_module(layout)
OUT=pathlib.Path(os.environ.get("VISUAL_EVIDENCE","visual-evidence"))
OUT.mkdir(parents=True,exist_ok=True)
GROUP=os.environ.get("AUDIT_GROUP","narrow")
cases={
 "narrow":[(280,568),(320,568),(360,640),(393,852),(430,932),(540,800)],
 "middle":[(600,900),(759,600),(760,600),(800,480),(844,390),(1024,600)],
 "wide":[(1024,768),(1280,720),(1440,900),(1920,1080)],
 "stress":[(320,568),(360,640),(600,800),(760,600),(1024,600),(844,390),(1440,900)],
}[GROUP]
configs=[("dark","100","100","normal"),("dim","100","100","normal"),("light","100","100","normal")] if GROUP!="stress" else [("dark","120","110","spacious"),("light","90","90","compact")]
now=1796256000000
long="שם ארוך במיוחד לבדיקת תצוגת שירים בעברית עם מספר מילים ותוספת תיאור והקלטה מלאה"
songs=[dict(id="audit-"+str(i),title=["שם שיר לדוגמה",long,"A very long English track name – mixed 2026","שיר נוסף לבדיקה","שם שיר לבדיקה"][i],artist="שם אמן ארוך לבדיקת גלישת טקסט" if i==1 else "אמן לדוגמה",album="אלבום לדוגמה",source=["nigun","news","bot","shmil","drive"][i],driveSourceName="תיקיית שירים ארוכה מאוד לבדיקת התצוגה",status="new",size=(i+1)*3456789,date=now,selectionEligible=True,fileName="long-file-name-"+("x"*45)+".mp3") for i in range(5)]
history=[dict(s,id="h"+s["id"],status="downloaded",localUri="content://fixture/"+s["id"]) for s in songs]
rows=[dict(eventId=i+1,song=s,existing=dict(title=s["title"],artist=s["artist"],name="שם קובץ "+("ארוך "*10)+".mp3",displayPath="/storage/emulated/0/Music/"+("long-directory/"*4)+"recording.mp3",evidence="history" if i%2 else "file",downloadedAt=now),createdAt=now,attempts=3,retryAvailable=True,reason="לא ניתן להשלים את ההורדה. החיבור לשרת הופסק באמצע העברת הקובץ.",word="ווקאלי",filterKind="word") for i,s in enumerate(songs[:2])]
fixture=dict(settings=dict(treeUri="content://fixture/music",treeName="תיקיית מוזיקה לבדיקה — אחסון פנימי",autoEnabled=True,autoEverEnabled=True,quotaMode="both",dailyLimitMb=500,monthlyLimitMb=5120,generalQuotaMode="monthly",generalMonthlyLimitMb=8192,dateMode="range",dateFrom="2026-11-11",dateTo="2026-12-03",lookbackDays=23,sourceShmil=True,driveEnabled=True,driveSources=[dict(id="drive-a",name="תיקיית עדכונים לבדיקה",url="https://drive.google.com/drive/folders/EXAMPLE",enabled=True)],excludedTitleWords=["לייב","ווקאלי","מחרוזת ארוכה לבדיקה"]),stats=dict(todayBytes=425*1048576,monthBytes=4200*1048576,downloadedCount=12345,downloadedThisMonth=987,generalMonthBytes=5000*1048576,networkUsage={"from":"2026-11-01","through":"2026-12-03","today":dict(total=200000000,breakdown={"saved":170000000,"scan":10000000,"failed":20000000}),"cycle":dict(total=5000000000,breakdown={"saved":4200000000,"scan":200000000,"metadata":100000000,"failed":500000000})}),songs=songs,catalogInfo=dict(query="",filter="new",total=237,returned=len(songs),matchingCount=237,eligibleCount=237,eligibleBytes=2400000000,unknownSizeCount=8),history=history,historyInfo=dict(query="",total=5,returned=5),duplicateLog=rows,failureLog=rows,filteredLog=rows,duplicateLogInfo=dict(query="",total=2,returned=2),failureLogInfo=dict(query="",total=2,returned=2),filteredLogInfo=dict(query="",total=2,returned=2),sources=[dict(id=x,status=y,matchingCount=123,eligibleCount=89,undatedCount=3,wordFilteredCount=2,lastSuccess=now,message="לא ניתן להשלים את כל הסריקה" if y=="partial" else "שגיאה זמנית בטעינת המקור" if y=="error" else "") for x,y in zip(["nigun","news","shmil","bot","drive"],["ok","partial","error","ok","ok"])],referenceIndex=dict(count=12345,name="תיקיית השוואה גדולה",selected=True,lastResult="נסרקו 12,345 קבצים, ללא שגיאות."),storageAccess=dict(supported=True,granted=True),calendarDefaults=dict(today="2026-12-03",hebrewMonthStart="2026-11-11",todayInfo=dict(year=5787)))
INIT="""window.Native={command:function(){return true},calendarDate:function(iso){let d=Number(iso.slice(-2));return JSON.stringify({ok:true,iso,year:5787,month:3,day:Math.min(30,d||1),monthLength:30,label:'כ״ג כסלו תשפ״ז',months:['תשרי','חשוון','כסלו','טבת','שבט','אדר א׳','אדר ב׳','ניסן','אייר','סיוון','תמוז','אב','אלול'].map((label,i)=>({value:i+1,label}))})},resolveHebrewDate:function(){return JSON.stringify({ok:true,iso:'2026-12-03'})}};"""
METRICS="""() => {
 const root=document.documentElement,nav=document.querySelector('.bottom-nav'),nv=nav.getBoundingClientRect();
 const visible=e=>{let r=e.getBoundingClientRect();return r.width>0&&r.height>0&&getComputedStyle(e).visibility!=='hidden'&&!e.closest('[hidden]')&&getComputedStyle(e).display!=='none'};
 const desc=e=>e.id?'#'+e.id:e.tagName.toLowerCase()+'.'+String(e.className).split(' ').slice(0,2).join('.');const over=[],clipped=[],tiny=[];
 for(const e of document.querySelectorAll('.screen.active *, .bottom-nav *, .select-menu:not([hidden]), dialog[open] *, #duplicate-review-overlay:not([hidden]) *')){
  if(!visible(e)||e.closest('svg')||e.closest('.brand-part')||e.classList.contains('visually-hidden')||e.classList.contains('sr-only'))continue;
  const r=e.getBoundingClientRect(),s=getComputedStyle(e);if(r.left < -2||r.right > innerWidth+2){if(!e.closest('.select-native')&&s.position!=='absolute')over.push({el:desc(e),x:Math.round(r.left),right:Math.round(r.right),text:(e.textContent||'').trim().slice(0,60)});}
  if(e.matches('button:not(.song-action),.select-trigger,.nav-item>span:last-of-type,.stat-metric,.section-heading h2,.setting-row strong,.song-title,.calendar-mode button')&&(e.scrollWidth>e.clientWidth+3||e.scrollHeight>e.clientHeight+3)&&e.textContent.trim())clipped.push({el:desc(e),client:[e.clientWidth,e.clientHeight],scroll:[e.scrollWidth,e.scrollHeight],overflow:[s.overflowX,s.overflowY],text:e.textContent.trim().slice(0,80)});
  if(e.matches('button, [role=combobox]')&&!e.disabled&&e.getAttribute('aria-hidden')!=='true'&&r.width>8&&r.height>8&&(r.width<36||r.height<36))tiny.push({el:desc(e),w:Math.round(r.width),h:Math.round(r.height),text:e.textContent.trim().slice(0,60)});
 }
 const row=Array.from(document.querySelectorAll('.bottom-nav .nav-item')).map(e=>{const t=e.querySelector('span:last-of-type')||e,r=t.getBoundingClientRect(),s=getComputedStyle(t);return {text:t.textContent,w:Math.round(r.width),h:Math.round(r.height),line:parseFloat(s.lineHeight)}});
 const songCopyWidths=Array.from(document.querySelectorAll('.search-row .song-copy')).filter(visible).map(e=>Math.round(e.getBoundingClientRect().width));
 const reviewButtons=Array.from(document.querySelectorAll('#duplicate-review-footer button,.duplicate-review-footer button')).filter(visible).map(e=>{const r=e.getBoundingClientRect();return {id:e.id,visible:r.top>=0&&r.bottom<=innerHeight+1&&r.left>=0&&r.right<=innerWidth+1,w:r.width,h:r.height}});
 return {songCopyWidths,reviewButtons,width:innerWidth,height:innerHeight,scrollWidth:root.scrollWidth,scrollHeight:root.scrollHeight,navWidth:nv.width,navHeight:nv.height,overflow:over.slice(0,25),clipped:clipped.slice(0,25),tiny:tiny.slice(0,40),nav:row};}"""
def audit(browser,generated,w,h,theme,ts,ds,density):
    key=f"{w}x{h}-{theme}-t{ts}-d{ds}-{density}"; folder=OUT/key;folder.mkdir(exist_ok=True)
    page=browser.new_page(viewport={"width":w,"height":h},device_scale_factor=1,locale="he-IL",reduced_motion="reduce")
    page.set_default_timeout(3000);errors=[];results=[]
    page.on("pageerror",lambda e:errors.append("JS: "+str(e)))
    page.route(layout.ORIGIN+"/**",lambda route:layout.serve(route,generated));page.add_init_script(INIT)
    page.goto(layout.ORIGIN+"/index.html");page.evaluate("document.fonts.ready")
    data=json.loads(json.dumps(fixture));data["settings"].update(theme=theme,textScale=ts,displayScale=ds,listDensity=density)
    page.evaluate("x=>window.onNativeState(x)",data)
    def tab(n):page.locator(".bottom-nav [data-tab="+n+"]").click()
    def click(s):page.locator(s).first.click()
    def capture(name,viewport=False):
        page.screenshot(path=folder/(name+".jpg"),type="jpeg",quality=82,full_page=not viewport,animations="disabled",timeout=15000)
        m=page.evaluate(METRICS);m.update(screen=name,case=key);results.append(m)
        assert m["scrollWidth"]<=w+1, f"Horizontal page overflow: {name}"
        if name in ("01-home","11-settings") and w<=540:
            banner="#home-brand-banner" if name=="01-home" else "#settings-brand-banner"
            assert page.locator(banner).evaluate("""e=>{const p=e.parentElement,host=p.parentElement,s=getComputedStyle(host),brand=getComputedStyle(p);return Math.abs(p.getBoundingClientRect().width-(host.clientWidth-parseFloat(s.paddingLeft||0)-parseFloat(s.paddingRight||0)))<=2 && brand.backgroundImage.includes('rgb(17, 3, 91)')&&brand.backgroundImage.includes('rgb(5, 4, 34)')}"""), f"Approved full-width branding: {name}"
        assert all(n["h"]<=n["line"]+2 for n in m["nav"]), f"Navigation labels wrap: {name}"
        assert not any("year-trigger" in x["el"] for x in m["clipped"]), f"Clipped year: {name}"
        if name=="02-search-results":
            assert len(m["songCopyWidths"])>=5 and min(m["songCopyWidths"])>=100, f"Search rows lack usable text width: {m['songCopyWidths']}"
        if name=="20-duplicate-review":
            assert len(m["reviewButtons"])==3 and all(x["visible"] and x["h"]>=43 for x in m["reviewButtons"]), f"Review action not accessible: {m['reviewButtons']}"
    def attempt(n,f,viewport=False):
        try:f();capture(n,viewport)
        except Exception as e:errors.append(n+": "+str(e)[:450])
    def search():
        tab("search")
        page.evaluate("x=>window.onNativeState(x)",dict(searchSongs=songs,searchInfo=dict(mode="name",query="שיר",requestKey="audit-name",status="complete",total=len(songs),returned=len(songs))))
    attempt("01-home",lambda:tab("home"));attempt("02-search-results",search)
    attempt("24-search-selected",lambda:click("#search-select-visible"))
    attempt("03-search-dates",lambda:click("[data-song-mode=dates]"));attempt("04-search-gregorian",lambda:click("#search-calendar-gregorian"));attempt("05-library",lambda:tab("library"))
    attempt("25-library-reset-confirm",lambda:click("#library-reset"),True)
    if page.locator("#confirm-dialog").evaluate("e=>e.open"):page.keyboard.press("Escape")
    attempt("06-journal-duplicates",lambda:tab("journal"));attempt("07-journal-details",lambda:click("[data-journal-details]"),True)
    if page.locator("#journal-detail-dialog").evaluate("e=>e.open"):click("#journal-detail-close")
    attempt("08-journal-failures",lambda:click("#activity-failures-tab"));attempt("09-journal-filtered",lambda:click("#activity-filtered-tab"))
    def src():
        tab("sources")
        for d in page.locator("#screen-sources details").all():d.evaluate("e=>e.open=true")
    attempt("10-sources-expanded",src);attempt("11-settings",lambda:tab("settings"))
    def settings(n):tab("settings");click("[data-settings-open="+n+"]")
    attempt("12-settings-schedule",lambda:settings("schedule"));attempt("13-settings-time-menu",lambda:click("#windowStart-hour-trigger"),True);page.keyboard.press("Escape")
    attempt("14-settings-quotas",lambda:settings("quotas"));attempt("15-settings-quota-menu",lambda:click("#quotaMode-trigger"),True);page.keyboard.press("Escape")
    attempt("16-settings-filter",lambda:settings("filter"));attempt("17-settings-storage",lambda:settings("storage"));attempt("18-settings-appearance",lambda:settings("appearance"));attempt("19-settings-theme-menu",lambda:click("#theme-trigger"),True);page.keyboard.press("Escape")
    def review():
        tab("home");page.evaluate("x=>window.onNativeState(x)",dict(duplicateReview=dict(token="audit-review",song=songs[1],existing=rows[0]["existing"],reason=rows[0]["reason"])))
    attempt("20-duplicate-review",review,True);page.evaluate("window.onNativeState({duplicateReview:{}})")
    def waiting():tab("home");page.evaluate('window.onNativeState({sync:{running:false,phase:"waiting",message:"העדכון מושהה עד לחידוש החיבור לרשת"}})')
    def running():tab("home");page.evaluate('window.onNativeState({sync:{running:true,phase:"downloading",message:"מוריד קובץ שמע לבדיקה",progress:47,done:3,total:237}})')
    attempt("21-home-waiting",waiting);attempt("22-home-downloading",running);attempt("23-confirm-stop",lambda:click("#main-sync-button"),True)
    if page.locator("#confirm-dialog").evaluate("e=>e.open"):page.keyboard.press("Escape")
    def empty_home():
        tab("home");page.evaluate('window.onNativeState({sync:{running:false,phase:"idle"},songs:[],catalogInfo:{total:0,returned:0,matchingCount:0,eligibleCount:0}})')
    attempt("26-home-empty",empty_home)
    page.close();return dict(case=key,results=results,errors=errors)
def contact_sheets(report):
    # Full-size screenshots remain in their own folders; contact sheets are for fast comparison.
    for screen in sorted({r["screen"] for case in report for r in case["results"]}):
        paths=[OUT/case["case"]/(screen+".jpg") for case in report if (OUT/case["case"]/(screen+".jpg")).is_file()]
        for i in range(0,len(paths),6):
            chunk=paths[i:i+6];canvas=Image.new("RGB",(1500,1000),"#e4e7ea");d=ImageDraw.Draw(canvas)
            for j,f in enumerate(chunk):
                im=Image.open(f).convert("RGB");im.thumbnail((490,465));x=j%3*500;y=j//3*500
                canvas.paste(im,(x+(500-im.width)//2,y+26));d.text((x+6,y+5),f.parent.name,fill="black")
            dest=OUT/"contact-sheets";dest.mkdir(exist_ok=True);canvas.save(dest/(screen+"-"+str(i//6)+".jpg"),quality=88)
if __name__=="__main__":
    report=[]
    with tempfile.TemporaryDirectory() as directory,sync_playwright() as p:
        generated=pathlib.Path(directory)
        subprocess.run(["python3",layout.GENERATE_TEXT,"--web-output",generated],check=True)
        browser=p.chromium.launch(executable_path=shutil.which("google-chrome") or shutil.which("chromium"))
        for w,h in cases:
            for config in configs:
                case=audit(browser,generated,w,h,*config);report.append(case)
                print(json.dumps({"case":case["case"],"screens":len(case["results"]),"errors":case["errors"],"horizontalOverflow":[r["screen"] for r in case["results"] if r["scrollWidth"]>r["width"]+1]},ensure_ascii=False),flush=True)
        browser.close()
    (OUT/"report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding="utf-8")
    contact_sheets(report)
    print("Captured",sum(len(c["results"]) for c in report),"screen states in",len(report),"configurations")
    if any(c["errors"] or len(c["results"]) != 26 for c in report): raise SystemExit("Incomplete visual evidence; review report.json")
