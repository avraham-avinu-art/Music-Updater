"""Only for disposable rooted QA emulators. Seed 12,000 library/history rows and a real future schedule."""
import hashlib,json,pathlib,sqlite3,subprocess,sys,tempfile,time
from xml.etree import ElementTree as ET
PKG="com.musicupdater.app"
BASE="/data/user/0/"+PKG
DB=BASE+"/databases/music-updater.db"
PREF=BASE+"/shared_prefs/settings.xml"
def adb(*args):
    return subprocess.check_output(["adb",*map(str,args)],text=True,timeout=60).strip()
def shell(*args):return adb("shell",*args)

def restore_transport():
    adb("wait-for-device")
    if shell("id","-u")!="0":
        adb("root")
        adb("wait-for-device")
    if shell("id","-u")!="0":
        raise RuntimeError("QA emulator lost root access")

def pull_checked(remote,local):
    """Read stopped application's QA files, never accept a partial transfer."""
    local=pathlib.Path(local)
    part=local.with_name(local.name+".part")
    errors=[]
    for attempt in range(4):
        try:
            if attempt:
                restore_transport()
            expected=shell("sha256sum",remote).split()[0]
            if len(expected)!=64:
                raise ValueError("Invalid remote SHA-256")
            if attempt<2:
                result=subprocess.run(["adb","pull",remote,str(part)],capture_output=True,text=True,timeout=60)
                if result.returncode:
                    raise RuntimeError("adb pull: "+(result.stderr or result.stdout).strip())
            else:
                # The sync service may fail while shell/exec-out still works.
                # This is a read-only fallback on a disposable rooted emulator.
                with part.open("wb") as output:
                    result=subprocess.run(["adb","exec-out","cat",remote],stdout=output,stderr=subprocess.PIPE,timeout=60)
                if result.returncode:
                    raise RuntimeError("adb exec-out: "+result.stderr.decode(errors="replace").strip())
            with part.open("rb") as data:
                actual=hashlib.file_digest(data,"sha256").hexdigest()
            if actual!=expected or shell("sha256sum",remote).split()[0]!=expected:
                raise ValueError("Remote database file changed or transfer checksum mismatch")
            part.replace(local)
            print("QA transfer verified",local.name,local.stat().st_size,flush=True)
            return
        except (OSError,ValueError,RuntimeError,IndexError,subprocess.SubprocessError) as exc:
            errors.append(str(exc))
            print("QA transfer attempt",attempt+1,"failed:",exc,flush=True)
            part.unlink(missing_ok=True)
            if attempt<3:time.sleep(2*(attempt+1))
    raise RuntimeError("Unable to transfer and verify "+remote+": "+"; ".join(errors))

def run(mode):
    assert shell("id","-u")=="0","Requires disposable userdebug test emulator"
    shell("am","force-stop",PKG)
    owner=shell("stat","-c","%u:%g",BASE)
    with tempfile.TemporaryDirectory() as td:
        p=pathlib.Path(td);dbpath=p/"music-updater.db";prefpath=p/"settings.xml"
        # Enumerate once with a successful shell request; a disconnected
        # transport must not be mistaken for an absent WAL or main DB.
        names=set(shell("ls","-1",BASE+"/databases").splitlines())
        if dbpath.name not in names:
            raise RuntimeError("Required QA database is missing")
        pull_checked(DB,dbpath)
        if dbpath.name+"-wal" in names:
            pull_checked(DB+"-wal",str(dbpath)+"-wal")
        pull_checked(PREF,prefpath)
        tree=ET.parse(prefpath);elem=tree.getroot().find("./string[@name='json']")
        settings=json.loads(elem.text)
        db=sqlite3.connect(dbpath)
        try:
            if db.execute("PRAGMA quick_check").fetchall()!=[("ok",)]:
                raise RuntimeError("QA database failed SQLite integrity check")
            if mode=="seed":
                now=int(time.time()*1000)
                library=[];history=[]
                for i in range(12000):
                    id="qa:history-%05d"%i
                    uri="file://"+BASE+"/files/Music/"+id.replace(":","-")+".mp3"
                    url="https://example.test/native-fixture/"+str(i)+".mp3"
                    song={"id":id,"source":"news","title":"QA history "+str(i),"artist":"Fixture","url":url,"size":1000000,"durationMs":120000}
                    encoded=json.dumps(song,ensure_ascii=False)
                    library.append((id,"news",encoded,"downloaded",uri,now-i,now-i,0,1))
                    history.append((id,url,encoded,"{}",uri,"fixture-%05d.mp3"%i,now-i,1000000))
                db.executemany("INSERT INTO songs(id,source,json,status,local_uri,updated,downloaded_at,catalog_active,library_visible) VALUES(?,?,?,?,?,?,?,?,?)",library)
                db.executemany("INSERT INTO download_history(song_id,remote_identity,song_json,metadata_json,original_uri,original_name,downloaded_at,size) VALUES(?,?,?,?,?,?,?,?)",history)
                db.execute("INSERT OR REPLACE INTO state(key,value) VALUES('search',?)",(json.dumps(dict(query="יעקב שוואקי",status="complete",message=""),ensure_ascii=False),))
                db.commit();db.execute("PRAGMA wal_checkpoint(TRUNCATE)");db.execute("PRAGMA journal_mode=DELETE")
                # Choose tomorrow, so the real periodic job must stay asleep today.
                today=int(shell("date","+%u"))%7
                tomorrow=(today+1)%7
                settings.update(autoEnabled=True,autoEverEnabled=True,treeUri="file://"+BASE+"/files/Music",treeName="QA Music",
                                updateDays=1<<tomorrow,windowStart="00:00",windowEnd="23:59",scanIntervalMinutes=30,searchRetention="keep",lookupSearchSizes=False)
                elem.text=json.dumps(settings,ensure_ascii=False)
                tree.write(prefpath,encoding="UTF-8",xml_declaration=True)
            else:
                assert db.execute("SELECT COUNT(*) FROM songs WHERE id LIKE 'qa:history-%' AND library_visible=1 AND status='downloaded'").fetchone()[0]==12000
                assert db.execute("SELECT COUNT(*) FROM download_history WHERE song_id LIKE 'qa:history-%'").fetchone()[0]==12000
                assert settings["autoEnabled"] is False and settings["autoEverEnabled"] is True
                assert settings["treeUri"] == "" and settings["treeName"] == ""
                assert settings["windowStart"] == "00:00" and settings["windowEnd"] == "23:59"
                assert settings["scanIntervalMinutes"] == 30
                assert settings["theme"]=="dim" and settings["excludedTitleWords"]==["upgrade-marker"]
                print("UPGRADE LARGE HISTORY PASS: 12000 library and history rows; private destination retired, schedule preferences retained")
        finally:db.close()
        if mode=="seed":
            shell("mkdir","-p",BASE+"/files/Music");shell("chown",owner,BASE+"/files/Music")
            shell("chmod","700",BASE+"/files/Music");shell("restorecon",BASE+"/files/Music")
            shell("rm","-f",DB+"-wal",DB+"-shm",BASE+"/shared_prefs/automatic-scheduler.xml")
            for local,remote in [(dbpath,DB),(prefpath,PREF)]:
                adb("push",local,remote);shell("chown",owner,remote);shell("chmod","600",remote);shell("restorecon",remote)
run(sys.argv[1])
