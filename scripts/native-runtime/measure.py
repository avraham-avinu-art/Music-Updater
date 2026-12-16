"""Real APK verification: do not conflate an emulator route failure with UI failure."""
import json,pathlib,re,subprocess,sys,time,xml.etree.ElementTree as ET
out=pathlib.Path("metrics")
out.mkdir(exist_ok=True)
pkg="com.musicupdater.app"
large="--upgrade" in sys.argv
wide="--wide" in sys.argv
limit_mib=120 if wide else 80
limit_kib=limit_mib*1024
# User-approved, bounded startup exception: only the first sample of a
# real successful catalog upgrade may exceed the ordinary idle PSS limit.
# This changes no application memory limit and never excuses CPU, swap,
# unexpected processes, failed migration, or any subsequent idle sample.
UPGRADE_PSS_GRACE_MS=90_000
UPGRADE_LIBRARY_UI_DEADLINE_S=20
rows=[];failures=[]
def shell(*args):
    return subprocess.check_output(["adb","shell",*args],text=True,stderr=subprocess.STDOUT).replace("\r","")
def dump():
    # uiautomator sometimes reports an error with exit status 0. Never read an old XML file.
    error=None
    for attempt in range(3):
        try:
            shell("rm","-f","/sdcard/native-window.xml")
            result=shell("uiautomator","dump","/sdcard/native-window.xml")
            if "ERROR" in result.upper():raise RuntimeError(result)
            return ET.fromstring(shell("cat","/sdcard/native-window.xml"))
        except (ET.ParseError,subprocess.CalledProcessError,RuntimeError) as e:
            error=e;time.sleep(1)
    raise RuntimeError("Fresh UI hierarchy unavailable") from error
def diagnostic(label):
    for name,cmd in [("connectivity",("dumpsys","connectivity")),("wifi",("cmd","wifi","status")),("airplane",("settings","get","global","airplane_mode_on")),("activity",("dumpsys","activity","activities")),("window",("dumpsys","window","windows"))]:
        try:(out/(label+"-"+name+".txt")).write_text(shell(*cmd))
        except Exception as e:(out/(label+"-"+name+".txt")).write_text(str(e))
    try:(out/(label+"-ui.xml")).write_text(ET.tostring(dump(),encoding="unicode"))
    except Exception as e:(out/(label+"-ui-error.txt")).write_text(str(e))
    try:(out/(label+".png")).write_bytes(subprocess.check_output(["adb","exec-out","screencap","-p"]))
    except Exception:pass
def active_route():
    value=shell("dumpsys","connectivity")
    match=re.search(r"(?m)^\s*Active default network:\s*(\S+)",value)
    if not match:raise AssertionError("Cannot read Android default network")
    return match.group(1).lower() not in {"none","null"}
def configure_network(connected):
    # In Android 15 airplane mode and remembered Wi-Fi settings can race.
    # Set airplane mode first, wait, then explicitly switch both transports.
    shell("cmd","connectivity","airplane-mode","disable" if connected else "enable")
    time.sleep(2)
    shell("svc","wifi","enable" if connected else "disable")
    shell("svc","data","enable" if connected else "disable")
def wait_for_pixel_launcher(tree):
    # Only the exact system Pixel Launcher ANR, which can also appear on a
    # normal phone after toggling radios. Never dismiss an app ANR.
    nodes=[n for n in tree.iter("node") if n.get("package")=="android"]
    if not any(n.get("resource-id")=="android:id/alertTitle" and
               n.get("text")=="Pixel Launcher isn't responding" for n in nodes):
        return False
    for n in nodes:
        if n.get("resource-id")=="android:id/aerr_wait" and n.get("enabled")=="true":
            x,y,X,Y=map(int,re.findall(r"\d+",n.get("bounds","")))
            if X>x and Y>y:
                shell("input","tap",str((x+X)//2),str((y+Y)//2))
                return True
    return False

def wait_network(connected,require_ui=True):
    label="online-transition" if connected else "offline-transition"
    configure_network(connected)
    route_deadline=time.monotonic()+60
    retried=False
    start=time.monotonic()
    while time.monotonic()<route_deadline:
        if active_route()==connected:
            # Verify stable route; the network handoff can briefly report none.
            time.sleep(2)
            if active_route()==connected:break
        if not retried and time.monotonic()-start>18:
            configure_network(connected);retried=True
        time.sleep(1)
    else:
        diagnostic(label+"-route-failed")
        raise AssertionError("EMULATOR_ROUTE_NOT_"+("ONLINE" if connected else "OFFLINE"))
    if require_ui:
        expected="חיבור לרשת זמין" if connected else "אין חיבור לרשת"
        deadline=time.monotonic()+30
        launcher_waits=0
        while time.monotonic()<deadline:
            try:
                tree=dump()
                if launcher_waits<2 and wait_for_pixel_launcher(tree):
                    launcher_waits+=1
                    (out/(label+"-launcher-wait-"+str(launcher_waits)+".xml")).write_text(ET.tostring(tree,encoding="unicode"))
                    print("SYSTEM PIXEL LAUNCHER ANR: selected Wait; verifying actual app and network again",flush=True)
                    time.sleep(2)
                    continue
                if active_route()==connected and any(n.get("package")==pkg and (expected in n.get("text","") or expected in n.get("content-desc","")) for n in tree.iter("node")):
                    (out/(label+"-ui.xml")).write_text(ET.tostring(tree,encoding="unicode"))
                    (out/(label+"-connectivity.txt")).write_text(shell("dumpsys","connectivity"))
                    print("NETWORK TRANSITION VERIFIED",label,flush=True);return
            except RuntimeError:pass
            time.sleep(1)
        diagnostic(label+"-ui-failed")
        raise AssertionError("NATIVE_UI_CONNECTIVITY_MISMATCH: system route="+str(active_route())+" expected="+str(connected))
def click(text,timeout=30,scroll_menu=False):
    until=time.monotonic()+timeout
    swipes=0
    while time.monotonic()<until:
        tree=dump()
        for n in tree.iter("node"):
            if n.get("package")==pkg and n.get("text")==text and n.get("enabled")=="true":
                x,y,X,Y=map(int,re.findall(r"\d+",n.get("bounds")))
                if X>x and Y>y:
                    shell("input","tap",str((x+X)//2),str((y+Y)//2));return
        if scroll_menu and swipes<5:
            scrolls=[]
            for n in tree.iter("node"):
                if n.get("package")==pkg and n.get("scrollable")=="true":
                    coords=list(map(int,re.findall(r"\d+",n.get("bounds",""))))
                    if len(coords)==4 and coords[3]-coords[1]>100 and coords[2]>coords[0]:scrolls.append(coords)
            if scrolls:
                x,y,X,Y=max(scrolls,key=lambda a:(a[2]-a[0])*(a[3]-a[1]))
                center=(x+X)//2;span=Y-y
                shell("input","swipe",str(center),str(y+span*4//5),str(center),str(y+span//5),"420")
                swipes+=1
        time.sleep(1)
    diagnostic("missing-control")
    raise AssertionError("Missing enabled UI control: "+text)
def submit_query(query):
    def field():
        return next((n for n in dump().iter("node")
                     if n.get("package")==pkg and n.get("class")=="android.widget.EditText"),None)
    # A retained search restores its scroll offset when returning from Home.
    # Locate the editable field again before replacing the previous query.
    for _ in range(6):
        node=field()
        if node is None:
            for view in dump().iter("node"):
                if view.get("package")==pkg and view.get("class")=="android.widget.ScrollView" and view.get("scrollable")=="true":
                    x,y,X,Y=map(int,re.findall(r"\d+",view.get("bounds")))
                    if Y-y>80 and X>x:
                        shell("input","swipe",str((x+X)//2),str(y+(Y-y)//5),str((x+X)//2),str(y+4*(Y-y)//5),"230")
                        break
            time.sleep(1)
            continue
        x,y,X,Y=map(int,re.findall(r"\d+",node.get("bounds")))
        shell("input","tap",str((x+X)//2),str((y+Y)//2))
        node=field()
        if node is None or node.get("focused")!="true":
            continue
        if node.get("text")!=query:
            if node.get("text") and node.get("text")!="הקלידו שם שיר או אמן":
                shell("input","keyevent","KEYCODE_MOVE_END",*(["KEYCODE_DEL"]*len(node.get("text"))))
            shell("input","text",query)
        node=field()
        if node is not None and node.get("focused")=="true" and node.get("text")==query:
            shell("input","keyevent","KEYCODE_ENTER")
            return
    diagnostic("search-input")
    raise AssertionError("Could not enter the query in the focused native search field")

if "--first-search" in sys.argv:
    click("חיפוש",timeout=20)
    query="יעקב שוואקי"
    submit_query(query)
    started=time.monotonic()
    deadline=started+25
    while time.monotonic()<deadline:
        tree=dump()
        # Assert that actual bound catalog rows are displayed, not a removed
        # page counter or a generic status message.
        result_titles=[n.get("text","").strip() for n in tree.iter("node")
                       if n.get("package")==pkg and n.get("resource-id")==pkg+":id/native_result_title"]
        if any(result_titles):break
        # The app no longer jumps on completion; navigate its actual viewport to the results.
        scrollers=[n for n in tree.iter("node") if n.get("package")==pkg and n.get("class")=="android.widget.ScrollView" and n.get("scrollable")=="true"]
        if scrollers:
            x,y,X,Y=map(int,re.findall(r"\d+",scrollers[-1].get("bounds")))
            if Y-y>80 and X>x: shell("input","swipe",str((x+X)//2),str(y+int((Y-y)*.8)),str((x+X)//2),str(y+int((Y-y)*.2)),"350")
        time.sleep(2)
    else:
        (out/"search-failed-window.xml").write_text(ET.tostring(tree,encoding="unicode"))
        raise AssertionError("Offline release search did not show rows: "+query)
    elapsed=time.monotonic()-started
    metric=dict(seconds=elapsed,query=query,title=next(filter(bool,result_titles)))
    (out/"upgrade-first-search.json").write_text(json.dumps(metric,ensure_ascii=False))
    print("UPGRADE_FIRST_SEARCH",metric)
    click("ראשי")
    if elapsed>25:raise AssertionError("First search exceeded 25 seconds")
    sys.exit(0)

def upgrade_activation_age_ms():
    # The marker contains the Android monotonic boot timestamp of the atomic
    # catalog swap. Never grant an exception based solely on --upgrade.
    logs=shell("logcat","-d","-v","brief","-s","CatalogQA")
    matches=re.findall(r"CATALOG_REPLACED bytes=\d+ elapsedRealtimeMs=(\d+)",logs)
    if not matches:return None
    now=int(float(shell("cat","/proc/uptime").split()[0])*1000)
    age=now-int(matches[-1])
    return age if age>=0 else None

def capture(label):
    if label.startswith("offline"):assert not active_route(),"Unexpected network route in "+label
    pids=shell("pidof",pkg).split()
    ps=shell("ps","-A","-o","PID,NAME")
    (out/(label+"-processes.txt")).write_text(ps)
    assert len(pids)==1,(label,pids)
    cpu=shell("top","-b","-n","4","-d","2")
    (out/(label+"-cpu.txt")).write_text(cpu)
    samples=[]
    for line in cpu.splitlines():
        fields=line.split()
        if fields and fields[0]==pids[0] and fields[-1]==pkg and len(fields)>=12:
            try:samples.append(float(fields[8]))
            except ValueError:pass
    (out/(label+"-connectivity.txt")).write_text(shell("dumpsys","connectivity"))
    text=shell("dumpsys","meminfo",pids[0])
    (out/(label+"-memory.txt")).write_text(text)
    pss=re.search(r"TOTAL PSS:\s+(\d+)",text)
    rss=re.search(r"TOTAL RSS:\s+(\d+)",text)
    # API30 Google APIs reports "TOTAL SWAP PSS:" without (KB).
    # All meminfo values are KiB; never treat missing evidence as zero.
    swap=re.search(r"TOTAL SWAP(?: PSS)?(?:\s*\(KB\))?:\s+(\d+)",text)
    assert pss,(label,text)
    sandboxes=[l for l in ps.splitlines() if "sandboxed_process" in l and l.strip() not in initial_sandboxes]
    memory=int(pss.group(1));sw=int(swap.group(1)) if swap else None
    cpu_ok=len(samples)>=3 and max(samples[-3:])<=2
    within_limit=memory<=limit_kib
    age=upgrade_activation_age_ms() if large and label=="visible-idle-large-history" else None
    grace=not within_limit and age is not None and age<=UPGRADE_PSS_GRACE_MS
    row=dict(stage=label,viewport="wide" if wide else "regular",pss_limit_mib=limit_mib,pss_mib=round(memory/1024,2),rss_mib=round(int(rss.group(1))/1024,2) if rss else None,swap_mib=round(sw/1024,2) if sw is not None else None,new_sandbox_processes=sandboxes,pass_pss=within_limit,pss_transient_exception=grace,upgrade_activation_age_ms=age,pass_pss_gate=within_limit or grace,cpu_samples=samples[-3:],pass_cpu=cpu_ok)
    if grace:
        print("UPGRADE_TRANSIENT_PSS observedMiB="+str(row["pss_mib"])+" ageMs="+str(age)+"; all following samples remain strict",flush=True)
    # Retain evidence of native heap vs. Java heap vs. SQLite cache, not
    # only the aggregate PSS, to diagnose any future strict-gate failure.
    for metric,pattern in (("native_heap_pss_kib",r"(?m)^\s*Native Heap\s+(\d+)"),
                           ("dalvik_heap_pss_kib",r"(?m)^\s*Dalvik Heap\s+(\d+)"),
                           ("sqlite_memory_kib",r"MEMORY_USED:\s+(\d+)"),
                           ("view_count",r"Views:\s+(\d+)")):
        match=re.search(pattern,text)
        if match:row[metric]=int(match.group(1))
    rows.append(row);print("MEMORY",json.dumps(row),flush=True)
    (out/"native-memory.json").write_text(json.dumps(rows,indent=2))
    if not row["pass_pss_gate"] or sandboxes or sw is None or sw>2048 or not cpu_ok:
        failures.append(row)
def launch():
    result=shell("am","start","-W","-n",pkg+"/.MainActivity")
    assert "Error" not in result,result
try:
    if wide:
        # The emulator may normalize or rotate the requested pixel dimensions.
        # Use the effective framebuffer and configuration, not exact wm strings.
        import struct
        shell("settings","put","system","font_scale","1.0")
        shell("settings","put","system","accelerometer_rotation","0")
        shell("wm","size","1366x728")
        shell("settings","put","system","user_rotation","0")
        time.sleep(2)
        def framebuffer():
            png=subprocess.check_output(["adb","exec-out","screencap","-p"])
            assert png[:8]==b"\x89PNG\r\n\x1a\n","Invalid screenshot"
            return struct.unpack(">II",png[16:24])
        w,h=framebuffer()
        if w<=h:
            shell("settings","put","system","user_rotation","1")
            time.sleep(2)
            w,h=framebuffer()
        assert w>h, "Wide test requires a real landscape viewport: "+str((w,h))
        shell("wm","density",str(max(72,round(w*160/1366))))
        time.sleep(2)
    for attempt in range(10):
        config=shell("am","get-config")
        width=re.search(r"(?:^|[\s-])w(\d+)dp",config)
        if width and (int(width.group(1))>=760)==wide:break
        time.sleep(1)
    (out/"viewport-config.txt").write_text(config+"\n"+shell("wm","size")+"\n"+shell("wm","density"))
    assert width and (int(width.group(1))>=760)==wide, "Wrong measured viewport class: "+config
    if wide:
        assert abs(int(width.group(1))-1366)<=32, "Wrong wide viewport width: "+config
        print("WIDE VIEWPORT VERIFIED",w,h,config,flush=True)
    wait_network(True,False)
    initial_sandboxes={l.strip() for l in shell("ps","-A","-o","PID,NAME").splitlines() if "sandboxed_process" in l}
    launch()
    # A successful am start can precede the first accessible activity frame.
    # Confirm the real foreground UI before measuring its rendered width.
    wait_network(True)
    if wide:
        window=shell("dumpsys","activity","activities")
        (out/"wide-app-activities.txt").write_text(window)
        tree=dump()
        (out/"wide-app-ui.xml").write_text(ET.tostring(tree,encoding="unicode"))
        root_bounds=[list(map(int,re.findall(r"\d+",n.get("bounds","")))) for n in tree.iter("node") if n.get("package")==pkg]
        span=max((b[2]-b[0] for b in root_bounds if len(b)==4),default=0)
        if span<w*.85:diagnostic("wide-viewport-failed")
        assert span>=w*.85, "Application does not occupy the wide display: "+str(span)
    time.sleep(35);capture("visible-idle-large-history" if large else "visible-idle")
    if large:
        # Measure the first real interaction without a fixed wait hiding slow
        # rendering. Includes adb/uiautomator overhead, so this is a broad
        # responsiveness gate, not a frame-time benchmark.
        interaction=time.monotonic()
        click("ספרייה",timeout=15)
        while True:
            visible=any(n.get("package")==pkg and n.get("text","").replace(",","")=="12000" for n in dump().iter("node"))
            seconds=time.monotonic()-interaction
            if visible or seconds>=UPGRADE_LIBRARY_UI_DEADLINE_S:break
            time.sleep(.25)
        timing={"stage":"first-library-after-upgrade","elapsed_seconds":round(seconds,3),
                "limit_seconds":UPGRADE_LIBRARY_UI_DEADLINE_S,"library_count_visible":visible,
                "includes_adb_overhead":True}
        (out/"upgrade-interaction.json").write_text(json.dumps(timing,indent=2))
        print("UPGRADE_INTERACTION",json.dumps(timing),flush=True)
        assert visible and seconds<=UPGRADE_LIBRARY_UI_DEADLINE_S,("Large library is not responsive after upgrade",timing)
        # Preserve the established sampling point; do not insert an extra
        # 35-second delay on top of the measured interaction.
        time.sleep(max(0,35-seconds))
        capture("visible-large-library")
        click("ראשי")
    wait_network(False)
    time.sleep(35);capture("offline-idle")
    click("חיפוש")
    query=pathlib.Path("deliver/query.txt").read_text().strip()
    submit_query(query)
    deadline=time.monotonic()+150
    while time.monotonic()<deadline:
        tree=dump()
        # Assert that actual bound catalog rows are displayed, not a removed
        # page counter or a generic status message.
        result_titles=[n.get("text","").strip() for n in tree.iter("node")
                       if n.get("package")==pkg and n.get("resource-id")==pkg+":id/native_result_title"]
        if any(result_titles):break
        # The app no longer jumps on completion; navigate its actual viewport to the results.
        scrollers=[n for n in tree.iter("node") if n.get("package")==pkg and n.get("class")=="android.widget.ScrollView" and n.get("scrollable")=="true"]
        if scrollers:
            x,y,X,Y=map(int,re.findall(r"\d+",scrollers[-1].get("bounds")))
            if Y-y>80 and X>x: shell("input","swipe",str((x+X)//2),str(y+int((Y-y)*.8)),str((x+X)//2),str(y+int((Y-y)*.2)),"350")
        time.sleep(2)
    else:
        (out/"search-failed-window.xml").write_text(ET.tostring(tree,encoding="unicode"))
        raise AssertionError("Offline release search did not show rows: "+query)
    (out/"search-window.xml").write_text(ET.tostring(tree,encoding="unicode"))
    if not large:
        (out/"search-results.png").write_bytes(subprocess.check_output(["adb","exec-out","screencap","-p"]))
    time.sleep(35);capture("offline-retained-search")
    click("ראשי");time.sleep(35);capture("offline-home-after-search")
    shell("input","keyevent","KEYCODE_HOME");time.sleep(35);capture("offline-background-after-search")
    launch();time.sleep(25);capture("offline-resume")
    if large:
        click("ספרייה");time.sleep(25);capture("offline-large-library")
    if not large:
        for screen,label in [("home","ראשי"),("search","חיפוש"),("library","ספרייה"),
                             ("journal","יומן"),("sources","מקורות"),("settings","הגדרות")]:
            if screen!="home":click(label)
            tree=dump()
            assert not any(n.get("class")=="android.webkit.WebView" for n in tree.iter("node"))
            (out/(screen+".png")).write_bytes(subprocess.check_output(["adb","exec-out","screencap","-p"]))
        for section,label in [("schedule","עדכונים ותזמון"),("quotas","מכסות ונפח גלישה"),
                              ("filter","העדפות וסינון הורדות"),("storage","אחסון ושמירה"),
                              ("appearance","תצוגה")]:
            click(label,scroll_menu=True)
            tree=dump()
            assert any(n.get("content-desc")=="חזרה להגדרות" for n in tree.iter("node")), section
            assert not any(n.get("class")=="android.webkit.WebView" for n in tree.iter("node")), section
            (out/("settings-"+section+".png")).write_bytes(subprocess.check_output(["adb","exec-out","screencap","-p"]))
            shell("input","keyevent","KEYCODE_BACK")

    assert not failures,failures
    print("Native memory and network gates passed",flush=True)
except Exception:
    diagnostic("failure")
    raise
