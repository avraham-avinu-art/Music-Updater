#!/usr/bin/env python3
"""Capture the actual reference APK and native candidate in identical Android conditions."""
import json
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
    "narrow-stress":(640,1136,"light","120","110","spacious"),
}
W,H,THEME,TEXT,DISPLAY,DENSITY=CASES[CASE]

def adb(*args,check=True,**kwargs):
    return subprocess.run(["adb",*map(str,args)],capture_output=True,check=check,**kwargs).stdout
def shell(*args,check=True):
    return adb("shell",*args,check=check).decode("utf-8","replace").replace("\r","")
def hierarchy():
    for _ in range(4):
        try:
            shell("rm","-f","/sdcard/parity-window.xml")
            result=shell("uiautomator","dump","/sdcard/parity-window.xml")
            if "ERROR" in result.upper():raise ValueError(result)
            return ET.fromstring(shell("cat","/sdcard/parity-window.xml"))
        except (ET.ParseError,ValueError,subprocess.CalledProcessError):
            time.sleep(1)
    raise RuntimeError("Could not obtain fresh Android UI hierarchy")
def bounds(node):
    values=re.findall(r"-?\d+",node.get("bounds",""))
    return tuple(map(int,values)) if len(values)==4 else (0,0,0,0)
def find_label(tree,label):
    matches=[]
    for node in tree.iter("node"):
        if node.get("package")!=PACKAGE or node.get("enabled")=="false":continue
        if label not in (node.get("text","").strip(),node.get("content-desc","").strip()):continue
        x,y,X,Y=bounds(node)
        if X>x and Y>y:matches.append((node.get("clickable")=="true",(X-x)*(Y-y),x,y,X,Y))
    return sorted(matches,reverse=True)[0] if matches else None
def click(label,scroll=False):
    for i in range(8):
        tree=hierarchy()
        item=find_label(tree,label)
        if item:
            _,_,x,y,X,Y=item
            shell("input","tap",str((x+X)//2),str((y+Y)//2))
            time.sleep(.65)
            return
        if scroll and i in (2,4,6):
            shell("input","swipe",str(W//2),str(int(H*.7)),str(W//2),str(int(H*.28)),"350")
        time.sleep(.45)
    raise AssertionError("Missing enabled UI control: "+label)
def capture(folder,name,native):
    tree=hierarchy()
    assert any(n.get("package")==PACKAGE for n in tree.iter("node")),name
    if native:
        assert not any(n.get("class")=="android.webkit.WebView" for n in tree.iter("node")),name
    (folder/(name+".xml")).write_text(ET.tostring(tree,encoding="unicode"),encoding="utf-8")
    data=adb("exec-out","screencap","-p")
    (folder/(name+".png")).write_bytes(data)
    print("CAPTURE",folder.name,name,flush=True)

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
    capture(folder,"home",native)
    click("חיפוש")
    capture(folder,"search-name",native)
    click("לפי תאריכים")
    capture(folder,"search-dates",native)
    click("ספרייה")
    capture(folder,"library",native)
    click("יומן")
    capture(folder,"journal-duplicates",native)
    click("הורדות שנכשלו")
    capture(folder,"journal-failures",native)
    click("נחסמו בסינון")
    capture(folder,"journal-filtered",native)
    click("מקורות")
    capture(folder,"sources",native)
    click("סדר המקורות",scroll=True)
    capture(folder,"sources-order",native)
    click("הגדרות")
    capture(folder,"settings",native)
    for name,label in (("schedule","עדכונים ותזמון"),("quotas","מכסות ונפח גלישה"),("filter","העדפות וסינון הורדות"),("storage","אחסון ושמירה"),("appearance","תצוגה")):
        click(label,scroll=True)
        capture(folder,"settings-"+name,native)
        try:click("חזרה להגדרות")
        except AssertionError:
            shell("input","keyevent","KEYCODE_BACK")
            time.sleep(.7)
    adb("uninstall",PACKAGE)

def compare():
    reference=OUT/"reference"
    current=OUT/"native"
    report={"case":CASE,"viewport_px":[W,H],"theme":THEME,"textScale":TEXT,"displayScale":DISPLAY,
            "reference":"1.0.38 (source commit 83349146436c04779ebde601cae9a8c5558e27d8)","screens":{}}
    for a in sorted(reference.glob("*.png")):
        b=current/a.name
        if not b.is_file():raise AssertionError("Missing matching native screenshot: "+a.name)
        im1=Image.open(a).convert("RGB")
        im2=Image.open(b).convert("RGB")
        if im1.size!=im2.size:raise AssertionError("Different screen dimensions")
        diff=ImageChops.difference(im1,im2)
        avg=sum(ImageStat.Stat(diff).mean)/3
        max_channel=ImageChops.lighter(ImageChops.lighter(*diff.split()[:2]),diff.split()[2])
        changed=sum(max_channel.histogram()[11:])/(im1.width*im1.height)
        # Report raw differences; a low mean is not proof of visual parity.
        report["screens"][a.stem]={"mean_absolute_channel_delta_0_255":round(avg,3),
                                   "fraction_pixels_delta_gt_10":round(changed,5)}
        panel=Image.new("RGB",(im1.width*2,im1.height+30),(24,24,24))
        panel.paste(im1,(0,30));panel.paste(im2,(im1.width,30))
        draw=ImageDraw.Draw(panel)
        draw.text((10,8),"Reference 1.0.38",fill="white")
        draw.text((im1.width+10,8),"Native candidate",fill="white")
        panel.save(OUT/("compare-"+a.name))
    assert len(report["screens"])==14,report["screens"].keys()
    (OUT/"comparison.json").write_text(json.dumps(report,indent=2,sort_keys=True))
    print(json.dumps(report,sort_keys=True),flush=True)

if __name__=="__main__":
    shell("settings","put","system","font_scale","1.0")
    shell("wm","size",f"{W}x{H}")
    shell("wm","density","320")
    shell("settings","put","system","accelerometer_rotation","0")
    shell("settings","put","system","user_rotation","0")
    shell("svc","power","stayon","true")
    shell("input","keyevent","KEYCODE_WAKEUP")
    shell("wm","dismiss-keyguard")
    shell("cmd","connectivity","airplane-mode","enable")
    shell("svc","wifi","disable")
    shell("svc","data","disable")
    try:
        collect(sys.argv[1],"reference",False)
        collect(sys.argv[2],"native",True)
        compare()
    finally:
        shell("wm","size","reset",check=False)
        shell("wm","density","reset",check=False)
