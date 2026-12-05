"""Measure the actual non-debuggable APK. Never substitute the probe UI."""
import json,pathlib,re,subprocess,time,xml.etree.ElementTree as ET
out=pathlib.Path("metrics")
pkg="com.musicupdater.app"
rows=[]
def shell(*args):
    return subprocess.check_output(["adb","shell",*args],text=True,stderr=subprocess.STDOUT).replace("\r","")
def dump():
    shell("uiautomator","dump","/sdcard/native-window.xml")
    return ET.fromstring(shell("cat","/sdcard/native-window.xml"))
def click(text,timeout=30):
    until=time.monotonic()+timeout
    while time.monotonic()<until:
        for n in dump().iter("node"):
            if n.get("text")==text and n.get("enabled")=="true":
                x,y,X,Y=map(int,re.findall(r"\d+",n.get("bounds")))
                shell("input","tap",str((x+X)//2),str((y+Y)//2))
                return
        time.sleep(1)
    raise AssertionError("Missing enabled UI control: "+text)
def capture(label):
    pids=shell("pidof",pkg).split()
    ps=shell("ps","-A","-o","PID,NAME")
    (out/(label+"-processes.txt")).write_text(ps)
    cpu=shell("top","-b","-n","4","-d","2")
    (out/(label+"-cpu.txt")).write_text(cpu)
    samples=[]
    for line in cpu.splitlines():
        fields=line.split()
        if fields and fields[0]==pids[0] and fields[-1]==pkg and len(fields)>=12:
            try:samples.append(float(fields[8]))
            except ValueError:pass
    assert len(samples)>=3,(label,"CPU samples missing",samples)
    assert max(samples[-3:])<=2.0,(label,"Idle CPU",samples)
    (out/(label+"-connectivity.txt")).write_text(shell("dumpsys","connectivity"))
    assert len(pids)==1,(label,pids)
    text=shell("dumpsys","meminfo",pids[0])
    (out/(label+"-memory.txt")).write_text(text)
    pss=re.search(r"TOTAL PSS:\s+(\d+)",text)
    rss=re.search(r"TOTAL RSS:\s+(\d+)",text)
    swap=re.search(r"TOTAL SWAP(?: PSS)?\s*\(KB\):\s+(\d+)",text)
    assert pss,(label,text)
    new_sandboxes=[l for l in ps.splitlines() if "sandboxed_process" in l and l.strip() not in initial_sandboxes]
    memory=int(pss.group(1));sw=int(swap.group(1)) if swap else None
    row=dict(stage=label,pss_mib=round(memory/1024,2),rss_mib=round(int(rss.group(1))/1024,2) if rss else None,swap_mib=round(sw/1024,2) if sw is not None else None,new_sandbox_processes=new_sandboxes,pass_pss=memory<=51200,cpu_samples=samples[-3:])
    rows.append(row);print("MEMORY",json.dumps(row),flush=True)
    (out/"native-memory.json").write_text(json.dumps(rows,indent=2))
    assert memory<=51200,(label,memory)
    assert not new_sandboxes,(label,new_sandboxes)
    assert sw is not None and sw<=2048,(label,sw)
def launch():
    result=shell("am","start","-W","-n",pkg+"/.MainActivity")
    assert "Error" not in result,result
shell("cmd","connectivity","airplane-mode","disable");shell("svc","wifi","enable");shell("svc","data","enable");time.sleep(8)
initial_sandboxes={l.strip() for l in shell("ps","-A","-o","PID,NAME").splitlines() if "sandboxed_process" in l}
launch();time.sleep(35);capture("visible-idle-large-history")
assert any("12000" in n.get("text","") for n in dump().iter("node")), "Large library count not displayed"
click("ספרייה");time.sleep(35);capture("visible-large-library")
click("בית")
shell("cmd","connectivity","airplane-mode","enable");shell("svc","wifi","disable");shell("svc","data","disable");time.sleep(35)
assert any("אין חיבור לרשת" in n.get("text","") for n in dump().iter("node")), "Device still online in release offline phase"
capture("offline-idle")
click("חיפוש")
for n in dump().iter("node"):
    if n.get("class")=="android.widget.EditText":
        x,y,X,Y=map(int,re.findall(r"\d+",n.get("bounds")))
        shell("input","tap",str((x+X)//2),str((y+Y)//2));break
else:raise AssertionError("No native search input")
query=pathlib.Path("deliver/query.txt").read_text().strip()
shell("input","text",query);click("חפש")
deadline=time.monotonic()+150
while time.monotonic()<deadline:
    tree=dump()
    texts=[n.get("text","") for n in tree.iter("node")]
    if any(re.match(r"1–\d+ מתוך \d+",t) for t in texts) and any(n.get("text")=="חפש" and n.get("enabled")=="true" for n in tree.iter("node")): break
    time.sleep(2)
else:
    (out/"search-failed-window.xml").write_text(ET.tostring(tree,encoding="unicode"))
    raise AssertionError("Offline release search did not show rows: "+query)
(out/"search-window.xml").write_text(ET.tostring(tree,encoding="unicode"))
time.sleep(35);capture("offline-retained-search")
click("בית");time.sleep(35);capture("offline-home-after-search")
shell("input","keyevent","KEYCODE_HOME");time.sleep(35);capture("offline-background-after-search")
launch();time.sleep(25);capture("offline-resume")
click("ספרייה");time.sleep(25);capture("offline-large-library")
print("Native upgrade memory gates passed",flush=True)
