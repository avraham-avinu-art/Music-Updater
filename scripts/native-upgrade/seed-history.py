"""Only for disposable rooted QA emulators. Seed 12,000 library/history rows and a real future schedule."""
import json,pathlib,sqlite3,subprocess,sys,tempfile,time
from xml.etree import ElementTree as ET
PKG="com.musicupdater.app"
BASE="/data/user/0/"+PKG
DB=BASE+"/databases/music-updater.db"
PREF=BASE+"/shared_prefs/settings.xml"
def adb(*args):
    return subprocess.check_output(["adb",*map(str,args)],text=True).strip()
def shell(*args):return adb("shell",*args)
def exists(path):return subprocess.run(["adb","shell","test","-f",path]).returncode==0
def run(mode):
    assert shell("id","-u")=="0","Requires disposable userdebug test emulator"
    shell("am","force-stop",PKG)
    owner=shell("stat","-c","%u:%g",BASE)
    with tempfile.TemporaryDirectory() as td:
        p=pathlib.Path(td);dbpath=p/"music-updater.db";prefpath=p/"settings.xml"
        for suffix in ("","-wal"):
            if exists(DB+suffix):adb("pull",DB+suffix,str(dbpath)+suffix)
        adb("pull",PREF,prefpath)
        tree=ET.parse(prefpath);elem=tree.getroot().find("./string[@name='json']")
        settings=json.loads(elem.text)
        db=sqlite3.connect(dbpath)
        try:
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
                assert settings["autoEnabled"] is True and settings["theme"]=="dim" and settings["excludedTitleWords"]==["upgrade-marker"]
                print("UPGRADE LARGE HISTORY PASS: 12000 library and history rows; automatic schedule retained")
        finally:db.close()
        if mode=="seed":
            shell("mkdir","-p",BASE+"/files/Music");shell("chown",owner,BASE+"/files/Music")
            shell("chmod","700",BASE+"/files/Music");shell("restorecon",BASE+"/files/Music")
            shell("rm","-f",DB+"-wal",DB+"-shm",BASE+"/shared_prefs/automatic-scheduler.xml")
            for local,remote in [(dbpath,DB),(prefpath,PREF)]:
                adb("push",local,remote);shell("chown",owner,remote);shell("chmod","600",remote);shell("restorecon",remote)
run(sys.argv[1])
