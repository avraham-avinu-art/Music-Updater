#!/usr/bin/env python3
"""Capture the actual reference APK and native candidate in identical Android conditions."""
import json
import collections
import io
import unicodedata
import os
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from PIL import Image, ImageChops, ImageDraw, ImageStat

PACKAGE="com.musicupdater.app"
OUT=pathlib.Path("parity-evidence")
OUT.mkdir(exist_ok=True)
CASE=os.environ.get("PARITY_CASE","phone-dark")
CASES={
    "phone-dark":(786,1704,"dark","100","100","normal"),
    "phone-dim":(786,1704,"dim","100","100","normal"),
    "phone-light":(786,1704,"light","100","100","normal"),
    "wide-dark":(1600,1200,"dark","100","100","normal"),
    "desktop-1366":(1366,728,"dark","100","100","normal"),
    "tablet-light":(1200,1600,"light","100","100","normal"),
    "narrow-stress":(640,1136,"light","120","110","spacious"),
}
W,H,THEME,TEXT,DISPLAY,DENSITY=CASES[CASE]
ACTUAL={}
NAV_POINTS={}
NAV_TOP=0
CURRENT_TAB="ראשי"
NAV_LABELS={"ראשי","חיפוש","ספרייה","יומן","מקורות","הגדרות"}

def adb(*args,check=True,**kwargs):
    # Preserve stderr; a failed transport and a failed remote command need
    # different diagnoses. Never repeat a tap/swipe or installation blindly.
    kwargs.setdefault("timeout",120)
    try:
        result=subprocess.run(["adb",*map(str,args)],capture_output=True,check=check,**kwargs)
        if result.returncode and not check:
            print("ADB diagnostic:",result.stderr.decode("utf-8","replace").strip(),flush=True)
        return result.stdout
    except subprocess.CalledProcessError as error:
        print("ADB failed:",str(error),error.stderr.decode("utf-8","replace").strip(),flush=True)
        raise
    except subprocess.TimeoutExpired as error:
        print("ADB timeout:",str(error),flush=True)
        if check:raise
        return b""
def shell(*args,check=True,timeout=120):
    return adb("shell",*args,check=check,timeout=timeout).decode("utf-8","replace").replace("\r","")
def hierarchy():
    last_error=None
    for attempt in range(10):
        # The shell-owned directory is independent of emulated external
        # storage. Unique names prevent reuse of stale XML after a failed dump.
        remote=f"/data/local/tmp/parity-window-{os.getpid()}-{time.monotonic_ns()}.xml"
        try:
            if attempt:
                adb("wait-for-device",timeout=20)
                if adb("get-state",timeout=10).strip()!=b"device":
                    raise ValueError("ADB device not ready")
                if shell("getprop","sys.boot_completed",timeout=10).strip()!="1":
                    raise ValueError("Android not ready for fresh UI hierarchy")
            result=shell("uiautomator","dump",remote,timeout=35)
            if "ERROR" in result.upper():raise ValueError(result)
            tree=ET.fromstring(shell("cat",remote,timeout=15))
            if tree.tag!="hierarchy" or not list(tree.iter("node")):
                raise ValueError("Empty or invalid fresh Android hierarchy")
            return tree
        except (ET.ParseError,ValueError,subprocess.CalledProcessError,subprocess.TimeoutExpired) as error:
            last_error=error
            print(f"Hierarchy retry {attempt+1}/10: {error}",flush=True)
            if attempt<9:time.sleep(min(8,1+attempt))
        finally:
            # This cleanup is not a prerequisite for the next unique dump.
            shell("rm","-f",remote,check=False,timeout=5)
    (OUT/"hierarchy-failed.png").write_bytes(adb("exec-out","screencap","-p",check=False,timeout=10))
    raise RuntimeError("Could not obtain fresh Android UI hierarchy") from last_error
def bounds(node):
    values=re.findall(r"-?\d+",node.get("bounds",""))
    return tuple(map(int,values)) if len(values)==4 else (0,0,0,0)
def initialize_navigation(tree):
    # The original WebView draws a fixed bottom bar, but Android 11 reports
    # stale scrolled accessibility coordinates for those same fixed buttons.
    # Capture and validate the real unscrolled navigation positions once per APK.
    global NAV_TOP,CURRENT_TAB
    CURRENT_TAB="ראשי"
    NAV_POINTS.clear()
    width,height=ACTUAL["pixels"]
    for label in NAV_LABELS:
        choices=[]
        for node in tree.iter("node"):
            if node.get("package")!=PACKAGE or node.get("clickable")!="true":continue
            if label not in (node.get("text","").strip(),node.get("content-desc","").strip()):continue
            x,y,X,Y=bounds(node)
            if 0<=x<X<=width and height*.6<=y<Y<=height:choices.append((y,x,X,Y))
        if not choices:raise AssertionError("Missing actual bottom navigation position: "+label)
        y,x,X,Y=max(choices)
        NAV_POINTS[label]=(x,y,X,Y)
    centers=[(b[0]+b[2])/2 for b in NAV_POINTS.values()]
    if len(set(centers))!=len(NAV_LABELS):raise AssertionError("Ambiguous navigation locations")
    button_top=min(b[1] for b in NAV_POINTS.values())
    container_tops=[bounds(n)[1] for n in tree.iter("node")
                    if n.get("package")==PACKAGE and "ניווט ראשי" in (n.get("text",""),n.get("content-desc",""))
                    and height*.55<bounds(n)[1]<=button_top and bounds(n)[3]>=button_top]
    NAV_TOP=min(container_tops) if container_tops else button_top-round(6*ACTUAL["density"]/160)
    print("FIXED_NAV",NAV_POINTS,"top",NAV_TOP,flush=True)

def navigation_top(tree):
    return NAV_TOP or ACTUAL.get("pixels",[W,H])[1]

def swipe_column(tree):
    width,height=screen_size(tree)
    # Keep the right search column selected after its heading scrolls off
    # screen. Use actual native pane bounds, with a WebView fallback.
    if ACTUAL.get("width_dp",0)>=760 and CURRENT_TAB=="חיפוש":
        panes=[]
        for n in tree.iter("node"):
            if n.get("package")!=PACKAGE or n.get("class")!="android.widget.ScrollView":continue
            x,y,X,Y=bounds(n)
            if x>=width*.46 and X-x>=width*.22 and Y-y>=height*.20:
                panes.append((Y-y,X-x,x,X))
        if panes:
            _,_,x,X=max(panes)
            return (x+X)//2
        return int(width*.76)
    return width//2

def native_scroll_rect(tree,target):
    names={"outer":"native_screen_scroll","controls":"native_search_controls_scroll","results":"native_results_scroll"}
    expected=PACKAGE+":id/"+names[target]
    for n in tree.iter("node"):
        if n.get("package")!=PACKAGE or n.get("resource-id")!=expected:continue
        x,y,X,Y=bounds(n)
        Y=min(Y,navigation_top(tree)-8)
        if X-x>=24 and Y-y>=48:return x,y,X,Y
    return None

def swipe_page(tree,towards_top=False,target=None):
    # Use the actual pane's visible bounds, not a global y-coordinate that
    # may start in a fixed heading or outside a short desktop pane.
    rect=None
    if target is not None:rect=native_scroll_rect(tree,target)
    elif CURRENT_TAB=="חיפוש":rect=native_scroll_rect(tree,"controls")
    if rect is None and target is None:rect=native_scroll_rect(tree,"outer")
    if rect is None:
        if target is not None:return False
        width,height=screen_size(tree)
        x=swipe_column(tree);top=int(height*.25);bottom=int(height*.75)
    else:
        left,y,right,Y=rect
        x=(left+right)//2
        if target=="outer" and native_scroll_rect(tree,"controls"):
            # A narrow outer gutter avoids a nested control/results pane.
            x=right-max(4,round(5*ACTUAL["density"]/160))
        top=y+max(8,round((Y-y)*.27));bottom=Y-max(8,round((Y-y)*.27))
    if bottom<=top:return False
    start,end=(top,bottom) if towards_top else (bottom,top)
    shell("input","swipe",str(x),str(start),str(x),str(end),"650")
    return True

def find_label(tree,label,allow_prefix=False,for_click=False):
    matches=[]
    bottom=navigation_top(tree)
    for node in tree.iter("node"):
        if node.get("package")!=PACKAGE or node.get("enabled")=="false":continue
        values=(node.get("text","").strip(),node.get("content-desc","").strip())
        exact=label in values
        composite=allow_prefix and node.get("clickable")=="true" and any(v.startswith(label+" ") for v in values)
        if not exact and not composite:continue
        x,y,X,Y=bounds(node)
        minimum=min(Y-y,round(44*ACTUAL["density"]/160)) if for_click else 12
        if label not in NAV_LABELS:Y=min(Y,bottom-8)
        if X>x and Y-y>=max(12,minimum):matches.append((exact,node.get("clickable")=="true",-(X-x)*(Y-y),x,y,X,Y))
    if not matches:return None
    _,clickable,area,x,y,X,Y=sorted(matches,reverse=True)[0]
    return clickable,-area,x,y,X,Y
def screen_size(tree):
    sizes=[bounds(n) for n in tree.iter("node") if n.get("package")==PACKAGE]
    width,height=ACTUAL.get("pixels",[W,H])
    return min(width,max((b[2] for b in sizes),default=width)),min(navigation_top(tree),height)
def click(label,scroll=False,allow_prefix=False):
    global CURRENT_TAB
    if label in NAV_POINTS:
        CURRENT_TAB=label
        x,y,X,Y=NAV_POINTS[label]
        shell("input","tap",str((x+X)//2),str((y+Y)//2));time.sleep(1.2)
        return
    # Prefer the currently visible control; resetting a long screen first can
    # move a short control out of view. Then traverse from the real top.
    if scroll and not find_label(hierarchy(),label,allow_prefix,for_click=True):restore_top()
    for i in range(56 if scroll else 8):
        tree=hierarchy()
        item=find_label(tree,label,allow_prefix,for_click=True)
        if item:
            _,_,x,y,X,Y=item
            shell("input","tap",str((x+X)//2),str((y+Y)//2))
            time.sleep(.65)
            return
        if scroll and i%2==1:
            if not swipe_page(tree):break
        time.sleep(.45)
    diagnostic=hierarchy()
    (OUT/"missing-control.xml").write_text(ET.tostring(diagnostic,encoding="unicode"),encoding="utf-8")
    (OUT/"missing-control.png").write_bytes(adb("exec-out","screencap","-p"))
    available=[n.get("text") or n.get("content-desc") for n in diagnostic.iter("node") if n.get("package")==PACKAGE and (n.get("text") or n.get("content-desc"))]
    raise AssertionError("Missing enabled UI control: "+label+"; visible="+repr(available[:50]))
def capture(folder,name,native):
    tree=hierarchy()
    assert any(n.get("package")==PACKAGE for n in tree.iter("node")),name
    with Image.open(io.BytesIO(adb("exec-out","screencap","-p"))) as shot:
        width,height=shot.size
        assert [width,height]==ACTUAL["pixels"],(name,"Display rotated or resized inside app",shot.size,ACTUAL)
    if native:
        assert not any(n.get("class")=="android.webkit.WebView" for n in tree.iter("node")),name
    (folder/(name+".xml")).write_text(ET.tostring(tree,encoding="unicode"),encoding="utf-8")
    data=adb("exec-out","screencap","-p")
    (folder/(name+".png")).write_bytes(data)
    print("CAPTURE",folder.name,name,flush=True)
    return tree

def semantic_signature(tree):
    return tuple((n.get("text"),n.get("content-desc"),n.get("bounds")) for n in tree.iter("node")
                 if n.get("package")==PACKAGE and (n.get("text") or n.get("content-desc")) and bounds(n)[2]>bounds(n)[0])
def restore_top(limit=None):
    # With a single long native scrolling surface the old equal-count reverse
    # swipes did not guarantee the starting viewport had been restored.
    limit=limit if limit is not None else (36 if CASE=="narrow-stress" else 20)
    tree=hierarchy()
    # A stable signature for one pane does not prove another pane is at
    # its top. Reset each independently and then the outer screen again.
    targets=(["outer","controls","results","outer","controls"] if native_scroll_rect(tree,"controls")
             else ["outer"] if native_scroll_rect(tree,"outer") else [None])
    for target in targets:
        previous=semantic_signature(tree)
        unchanged=0
        for _ in range(limit):
            if not swipe_page(tree,True,target):break
            time.sleep(.55)
            tree=hierarchy()
            signature=semantic_signature(tree)
            unchanged=unchanged+1 if signature==previous else 0
            if unchanged>=2:break
            previous=signature

def capture_scroll(folder,name,native,max_pages=None,required_label=None):
    """Record the initial viewport and scroll evidence; require the requested
    state to become genuinely visible at least once, even below the fold."""
    if max_pages is None:max_pages=24 if CASE=="narrow-stress" else 12
    tree=capture(folder,name,native)
    previous=semantic_signature(tree)
    seen=required_label is None or bool(find_label(tree,required_label))
    count=0
    for i in range(1,max_pages+1):
        if not swipe_page(tree):break
        time.sleep(.65)
        new=hierarchy()
        signature=semantic_signature(new)
        if signature==previous:break
        new=capture(folder,name+"--scroll-%02d"%i,native)
        seen=seen or bool(required_label and find_label(new,required_label))
        previous=semantic_signature(new)
        tree=new;count+=1
    if count:restore_top()
    if not seen:
        diagnostic=hierarchy()
        (OUT/"wrong-screen.xml").write_text(ET.tostring(diagnostic,encoding="unicode"),encoding="utf-8")
        (OUT/"wrong-screen.png").write_bytes(adb("exec-out","screencap","-p"))
        raise AssertionError("Required label never visible in captured screen: "+str(required_label))
    return count

def assert_visible(label,allow_prefix=False):
    for _ in range(6):
        tree=hierarchy()
        if find_label(tree,label,allow_prefix):return
        time.sleep(.5)
    (OUT/"wrong-screen.xml").write_text(ET.tostring(tree,encoding="unicode"),encoding="utf-8")
    (OUT/"wrong-screen.png").write_bytes(adb("exec-out","screencap","-p"))
    raise AssertionError("Wrong screen or missing visible title: "+label)

def seed():
    values={"theme":THEME,"textScale":TEXT,"displayScale":DISPLAY,"listDensity":DENSITY,
            "autoEnabled":False,"quotaMode":"both","dailyLimitMb":500,"monthlyLimitMb":5120,
            "generalQuotaMode":"monthly","generalMonthlyLimitMb":8192,"dateMode":"range",
            "dateFrom":"2026-11-11","dateTo":"2026-12-03","dateCalendar":"hebrew",
            "excludedTitleWords":["בדיקה","דוגמה"],"lookupSearchSizes":False}
    root=ET.Element("map")
    ET.SubElement(root,"string",name="json").text=json.dumps(values,ensure_ascii=False)
    raw=ET.tostring(root,encoding="utf-8",xml_declaration=True)
    adb("shell","am","force-stop",PACKAGE)
    adb("shell",f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/settings.xml'",input=raw)
    saved=shell("run-as",PACKAGE,"cat","shared_prefs/settings.xml")
    assert json.loads(ET.fromstring(saved).find("string").text)["theme"]==THEME

def date_popup(tree,native,part):
    for node in tree.iter("node"):
        if node.get("package")!=PACKAGE or node.get("class")!="android.widget.ListView":continue
        rid=node.get("resource-id","")
        if native and rid==PACKAGE+":id/reference_choice_list":return node
        if not native and rid.endswith("-menu") and part in (node.get("text"),node.get("content-desc")):return node
    return None

def capture_date_choice(folder,name,native,part):
    restore_top()
    for _ in range(28):
        tree=hierarchy()
        choices=[]
        for node in tree.iter("node"):
            if node.get("package")!=PACKAGE or node.get("clickable")!="true":continue
            label=node.get("content-desc","")+" "+node.get("text","")
            if native:
                match=("מתאריך — "+part+" —") in label
            else:
                match=node.get("class")=="android.widget.Spinner" and any(x.strip().startswith(part+" ") for x in (node.get("text",""),node.get("content-desc","")))
            if not match:continue
            x,y,X,Y=bounds(node)
            # Tap only the visible intersection above fixed navigation.
            y=max(0,y);Y=min(Y,navigation_top(tree)-8)
            if X-x>=12 and Y-y>=max(12,round(24*ACTUAL["density"]/160)):
                choices.append((y,x,X,Y))
        if choices:
            y,x,X,Y=min(choices)
            shell("input","tap",str((x+X)//2),str((y+Y)//2))
            time.sleep(.6)
            popup=hierarchy()
            menu=date_popup(popup,native,part)
            assert menu is not None,("Dropdown did not open",name,folder.name)
            assert len([n for n in menu.iter("node") if n.get("text") and bounds(n)[2]>bounds(n)[0]])>=2,("No real visible options",name)
            capture(folder,name,native)
            # Both APKs explicitly handle Android Back for an open choice menu.
            # A coordinate tap can hit the search-mode switch on a narrow
            # reference viewport and silently change from date to name mode.
            shell("input","keyevent","KEYCODE_BACK")
            for _ in range(5):
                time.sleep(.5)
                if date_popup(hierarchy(),native,part) is None:break
            else:
                (OUT/"dropdown-still-open.png").write_bytes(adb("exec-out","screencap","-p"))
                raise AssertionError("Dropdown still open: "+name)
            return
        before=semantic_signature(tree)
        if not swipe_page(tree):break
        time.sleep(.35)
        after=hierarchy()
        if native and semantic_signature(after)==before and native_scroll_rect(after,"controls"):
            swipe_page(after,False,"outer")
            time.sleep(.35)
    diagnostic=hierarchy()
    (OUT/"missing-date-selector.xml").write_text(ET.tostring(diagnostic,encoding="unicode"),encoding="utf-8")
    (OUT/"missing-date-selector.png").write_bytes(adb("exec-out","screencap","-p"))
    labels=[(n.get("text"),n.get("content-desc"),n.get("bounds")) for n in diagnostic.iter("node") if n.get("package")==PACKAGE and (n.get("text") or n.get("content-desc"))]
    raise AssertionError("Date selector not found: "+part+"; role="+folder.name+"; tab="+CURRENT_TAB+"; visible="+repr(labels[:50]))

def dp_top():
    return int(ACTUAL["density"]/160*32)

def collect(apk,role,native):
    folder=OUT/role
    folder.mkdir(exist_ok=True)
    adb("uninstall",PACKAGE,check=False)
    assert b"Success" in adb("install",apk)
    if int(shell("getprop","ro.build.version.sdk").strip())>=33:
        adb("shell","pm","grant",PACKAGE,"android.permission.POST_NOTIFICATIONS",check=False)
    seed()
    shell("am","start","-W","-n",PACKAGE+"/.MainActivity")
    for _ in range(15):
        if find_label(hierarchy(),"חיפוש"):break
        time.sleep(1)
    else:raise AssertionError("Application navigation not available")
    initialize_navigation(hierarchy())
    capture_scroll(folder,"home",native)
    click("חיפוש");assert_visible("אפשרויות חיפוש")
    capture_scroll(folder,"search-name",native)
    click("לפי תאריכים",scroll=True)
    # At 320dp with 120% text and 110% display scale, the reference date
    # heading is below the fixed navigation at first. Verify it by scrolling,
    # rather than falsely failing a successful mode change.
    capture_scroll(folder,"search-dates",native,required_label="מתאריך")
    capture_date_choice(folder,"open-hebrew-month",native,"חודש")
    capture_date_choice(folder,"open-hebrew-year",native,"שנה")
    click("ספרייה");assert_visible("הספרייה")
    capture_scroll(folder,"library",native)
    click("יומן");assert_visible("שירים שדולגו ככפולים")
    capture_scroll(folder,"journal-duplicates",native)
    click("נכשלו" if native else "הורדות שנכשלו",scroll=True)
    capture_scroll(folder,"journal-failures",native,required_label="הורדות שלא הושלמו")
    click("נחסמו" if native else "נחסמו בסינון",scroll=True)
    capture_scroll(folder,"journal-filtered",native,required_label="שירים שנחסמו בסינון")
    click("מקורות");assert_visible("מקורות להורדה")
    capture_scroll(folder,"sources",native)
    click("סדר המקורות",scroll=True)
    capture_scroll(folder,"sources-order",native)
    click("הגדרות");assert_visible("עדכונים ותזמון",True)
    capture_scroll(folder,"settings",native)
    for name,label in (("schedule","עדכונים ותזמון"),("quotas","מכסות ונפח גלישה"),("filter","העדפות וסינון הורדות"),("storage","אחסון ושמירה"),("appearance","תצוגה")):
        click(label,scroll=True,allow_prefix=True)
        assert_visible(label)
        capture_scroll(folder,"settings-"+name,native)
        try:click("חזרה להגדרות",scroll=True)
        except AssertionError:
            shell("input","keyevent","KEYCODE_BACK")
            time.sleep(.7)
    adb("uninstall",PACKAGE)

def canonical(text):
    text=unicodedata.normalize("NFC",text)
    return " ".join(text.replace("\u200e","").replace("\u200f","").split())

def visible_labels(folder,screen):
    labels={}
    for path in sorted(folder.glob(screen+"*.xml")):
        if path.stem!=screen and not path.stem.startswith(screen+"--scroll-"):continue
        for node in ET.parse(path).iter("node"):
            if node.get("package")!=PACKAGE:continue
            x,y,X,Y=bounds(node)
            if X<=x or Y<=y:continue
            for attr in ("text","content-desc"):
                text=canonical(node.get(attr,""))
                if not text:continue
                labels.setdefault(text,{"first_capture":path.stem,"first_bounds":[x,y,X,Y],"kind":attr})
    return labels

def body_box(folder,stem,size):
    # Use the actual largest application bounds instead of the clock/status bar.
    tree=ET.parse(folder/(stem+".xml"))
    candidates=[]
    for node in tree.iter("node"):
        if node.get("package")!=PACKAGE:continue
        x,y,X,Y=bounds(node)
        if 0<=x<X<=size[0] and 0<=y<Y<=size[1]:
            candidates.append(((X-x)*(Y-y),x,y,X,Y))
    if not candidates:return (0,0,*size)
    _,x,y,X,Y=max(candidates)
    return x,y,X,Y

def compare_pair(a,b):
    im1=Image.open(a).convert("RGB")
    im2=Image.open(b).convert("RGB")
    if im1.size!=im2.size:raise AssertionError("Different screen dimensions")
    width,height=im1.size
    box1=body_box(a.parent,a.stem,im1.size)
    box2=body_box(b.parent,b.stem,im2.size)
    if a.stem.startswith("open-"):
        # A modal native list can be the only accessible window; compare the
        # whole visible display below the status bar, not a cropped popup.
        inset=round(24*ACTUAL["density"]/160)
        shared=(0,inset,width,height-round(48*ACTUAL["density"]/160))
    else:
        shared=(max(box1[0],box2[0]),max(box1[1],box2[1]),min(box1[2],box2[2]),min(box1[3],box2[3]))
    if shared[2]<=shared[0] or shared[3]<=shared[1]:raise AssertionError("No shared app viewport")
    region1=im1.crop(shared)
    region2=im2.crop(shared)
    diff=ImageChops.difference(region1,region2)
    avg=sum(ImageStat.Stat(diff).mean)/3
    max_channel=ImageChops.lighter(ImageChops.lighter(*diff.split()[:2]),diff.split()[2])
    changed=sum(max_channel.histogram()[11:])/(diff.width*diff.height)
    panel=Image.new("RGB",(width*2,height+30),(24,24,24))
    panel.paste(im1,(0,30));panel.paste(im2,(width,30))
    draw=ImageDraw.Draw(panel)
    draw.text((10,8),"Reference 1.0.38",fill="white")
    draw.text((width+10,8),"Native candidate",fill="white")
    panel.save(OUT/("compare-"+a.name))
    return {"mean_absolute_channel_delta_0_255":round(avg,3),
            "fraction_pixels_delta_gt_10":round(changed,5),"app_comparison_region":shared}

def compare():
    reference=OUT/"reference"
    current=OUT/"native"
    report={"case":CASE,"viewport_px":[W,H],"theme":THEME,"textScale":TEXT,"displayScale":DISPLAY,
            "actual_display":ACTUAL,"reference":"1.0.38 (source commit 83349146436c04779ebde601cae9a8c5558e27d8)",
            "screens":{},"scroll_counts":{},"scroll_comparisons":{},"text_audit":{}}
    for a in sorted(reference.glob("*.png")):
        if "--scroll-" in a.stem:continue
        b=current/a.name
        if not b.is_file():raise AssertionError("Missing matching native screenshot: "+a.name)
        report["screens"][a.stem]=compare_pair(a,b)
        ref_scroll={p.name:p for p in reference.glob(a.stem+"--scroll-*.png")}
        native_scroll={p.name:p for p in current.glob(a.stem+"--scroll-*.png")}
        report["scroll_counts"][a.stem]={"reference":len(ref_scroll),"native":len(native_scroll)}
        report["scroll_comparisons"][a.stem]={
            "paired":{name:compare_pair(ref_scroll[name],native_scroll[name]) for name in sorted(ref_scroll.keys()&native_scroll.keys())},
            "reference_only":sorted(ref_scroll.keys()-native_scroll.keys()),
            "native_only":sorted(native_scroll.keys()-ref_scroll.keys())}
        ref=visible_labels(reference,a.stem)
        nat=visible_labels(current,a.stem)
        def found(label,other):
            return label in other or any(label in v for v in other)
        report["text_audit"][a.stem]={
            "reference_labels":len(ref),"native_labels":len(nat),
            "reference_not_found":{label:loc for label,loc in ref.items() if not found(label,nat)},
            "native_not_found":{label:loc for label,loc in nat.items() if not found(label,ref)}}
    required={"home","search-name","search-dates","open-hebrew-month","open-hebrew-year","library",
              "journal-duplicates","journal-failures","journal-filtered","sources","sources-order","settings",
              "settings-schedule","settings-quotas","settings-filter","settings-storage","settings-appearance"}
    assert set(report["screens"])==required,(required-set(report["screens"]),set(report["screens"])-required)
    (OUT/"comparison.json").write_text(json.dumps(report,indent=2,sort_keys=True,ensure_ascii=False),encoding="utf-8")
    print(json.dumps({k:v for k,v in report.items() if k not in ("text_audit","scroll_comparisons")},sort_keys=True),flush=True)

def configure_display():
    shell("settings","put","system","font_scale","1.0")
    shell("settings","put","system","accelerometer_rotation","0")
    wide=CASE in ("wide-dark","tablet-light","desktop-1366")
    # Use actual landscape dimensions directly; Android 11 may ignore the
    # user_rotation setting before an Activity is started.
    shell("wm","size",f"{W}x{H}")
    shell("settings","put","system","user_rotation","0")
    time.sleep(1.5)
    with Image.open(io.BytesIO(adb("exec-out","screencap","-p"))) as shot:width,height=shot.size
    if CASE in ("wide-dark","desktop-1366") and width<=height:raise AssertionError("Landscape case is not landscape: "+str((width,height)))
    if CASE=="tablet-light" and width>=height:raise AssertionError("Tablet portrait case is not portrait: "+str((width,height)))
    target_dp=1366 if CASE=="desktop-1366" else 800 if wide else 320 if CASE=="narrow-stress" else 393
    density=max(72,round(width*160/target_dp))
    shell("wm","density",str(density));time.sleep(1.0)
    config=shell("am","get-config")
    match=re.search(r"(?:^|[\s-])w(\d+)dp",config)
    actual_dp=int(match.group(1)) if match else round(width*160/density)
    if CASE=="desktop-1366" and abs(actual_dp-target_dp)>32 or wide and actual_dp<760 or not wide and abs(actual_dp-target_dp)>16:
        raise AssertionError("Incorrect actual UI width: "+str(actual_dp)+"; "+config)
    ACTUAL.update(pixels=[width,height],density=density,width_dp=actual_dp,configuration=config.strip())
    print("DISPLAY_ACTUAL",json.dumps(ACTUAL),shell("wm","size"),shell("wm","density"),flush=True)

if __name__=="__main__":
    try:
        configure_display()
        shell("svc","power","stayon","true")
        # Input service may briefly restart after a display override. Verify
        # the device is actually awake, rather than failing on a transient key.
        for _ in range(5):
            shell("input","keyevent","KEYCODE_WAKEUP",check=False)
            shell("wm","dismiss-keyguard",check=False)
            if re.search(r"mWakefulness=Awake|Display Power: state=ON",shell("dumpsys","power")):break
            time.sleep(2)
        else:raise RuntimeError("Emulator did not become awake")
        shell("cmd","connectivity","airplane-mode","enable")
        shell("svc","wifi","disable")
        shell("svc","data","disable")
        collect(sys.argv[1],"reference",False)
        collect(sys.argv[2],"native",True)
        compare()
    except Exception:
        (OUT/"failure-screen.png").write_bytes(adb("exec-out","screencap","-p",check=False))
        (OUT/"failure-logcat.txt").write_bytes(adb("logcat","-d",check=False))
        (OUT/"failure-windows.txt").write_text(shell("dumpsys","window",check=False),encoding="utf-8")
        raise
    finally:
        shell("wm","size","reset",check=False)
        shell("wm","density","reset",check=False)
        shell("settings","put","system","user_rotation","0",check=False)
