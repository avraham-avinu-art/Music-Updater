#!/usr/bin/env python3
"""Actual old APK catalog -> bloated prior archive -> offline upgrade audit."""
import json, pathlib, sqlite3, subprocess, sys, tempfile, zipfile
PKG="com.musicupdater.app"
BASE="/data/user/0/"+PKG
DB=BASE+"/databases/search-archive.db"
ASSET="assets/catalog-ready-20261203.db"
SENTINEL="qa:retained-live-catalog"
BOT_ALIAS="qa:old-bot-serial"
BOT_OTHER="qa:distinct-bot-file"
BOT_OTHER_DRIVE="qaDistinctBotDriveIdentity12345"
BOT_DURATION=123456
def bot_fixture(apk):
    # Prefer a duration gap. Once all durations are present test transfer
    # of a missing checksum and preservation of the packaged duration.
    with tempfile.TemporaryDirectory() as temp:
        path=pathlib.Path(temp)/"candidate.db"
        with zipfile.ZipFile(apk) as z:path.write_bytes(z.read(ASSET))
        with sqlite3.connect(path) as db:
            for raw,size,duration,md5 in db.execute("SELECT i.item,f.size,f.duration_ms,f.observed_md5 FROM items i JOIN catalog_file_info f ON f.source=i.source AND f.id=i.id WHERE i.source='bot' AND f.size>0 ORDER BY f.duration_ms>0, f.observed_md5!='', i.id"):
                v=json.loads(raw)
                if v.get("driveId") and v.get("url") and (not duration and not v.get("durationMs") or not md5 and not v.get("observedMd5")):
                    v["durationMs"]=duration or v.get("durationMs",0)
                    v["observedMd5"]=md5 or v.get("observedMd5") or "0123456789abcdef0123456789abcdef"
                    v["size"]=size
                    return v
    raise AssertionError("No suitable Bot fixture in candidate catalog")
def adb(*args):
    return subprocess.check_output(["adb",*map(str,args)],text=True).strip()
def seed(apk,current_apk=None):
    adb("root");adb("wait-for-device");adb("shell","am","force-stop",PKG)
    owner=adb("shell","stat","-c","%u:%g",BASE)
    with tempfile.TemporaryDirectory() as temp:
        path=pathlib.Path(temp)/"previous.db"
        with zipfile.ZipFile(apk) as z:path.write_bytes(z.read(ASSET))
        with sqlite3.connect(path) as db:
            sample=db.execute("SELECT item FROM items WHERE source='nigun' LIMIT 1").fetchone()[0]
            value=json.loads(sample);value.update(id=SENTINEL,title="QA retained archive marker",url="https://nigun.pages.dev/dl/qa-retained.mp3",revision="qa",size=123456,durationMs=123000)
            db.execute("INSERT INTO items VALUES(?,?,?,?,?,?)",("nigun",SENTINEL,0,0,json.dumps(value),"qa retained archive marker"))
            db.execute("INSERT INTO catalog_file_info VALUES(?,?,?,?,?,?,?,?,?,?)",("nigun",SENTINEL,value["url"],"qa",123456,0,123456789,123000,"","qa"))
            if current_apk:
                bot=bot_fixture(current_apk)
                alias=dict(bot,id=BOT_ALIAS,durationMs=BOT_DURATION)
                distinct=dict(alias,id=BOT_OTHER,driveId=BOT_OTHER_DRIVE,url="https://drive.google.com/uc?export=download&id="+BOT_OTHER_DRIVE)
                for row in (alias,distinct):
                    db.execute("INSERT INTO items VALUES(?,?,?,?,?,?)",("bot",row["id"],row.get("date",0),row.get("dateEnd",0) or row.get("date",0),json.dumps(row),"qa bot identity migration"))
                    db.execute("INSERT INTO catalog_file_info VALUES(?,?,?,?,?,?,?,?,?,?)",("bot",row["id"],row["url"],row.get("revision",""),row["size"],0,123456789,BOT_DURATION,row.get("observedMd5",""),"qa"))
                # Force the replacement path even if old and new seed inputs
                # happen to be the same snapshot.
                db.execute("UPDATE seed_imports SET version='qa-previous-snapshot'")
            db.execute("CREATE TABLE obsolete_padding(blob)")
            db.execute("INSERT INTO obsolete_padding VALUES(zeroblob(33554432))")
            db.execute("DROP TABLE obsolete_padding")
        print("UPGRADE_OLD_ARCHIVE bytes",path.stat().st_size)
        adb("shell","mkdir","-p",BASE+"/databases")
        adb("shell","rm","-f",DB+"-wal",DB+"-shm",DB+"-journal")
        adb("push",path,DB);adb("shell","chown",owner,DB);adb("shell","chmod","600",DB);adb("shell","restorecon",DB)
def verify(apk,check_alias=False):
    adb("shell","am","force-stop",PKG)
    with tempfile.TemporaryDirectory() as temp:
        path=pathlib.Path(temp)/"current.db"
        adb("pull",DB,path)
        with zipfile.ZipFile(apk) as z:
            version=z.read("assets/catalog-version.txt").decode().strip()
            packaged=z.getinfo(ASSET).file_size
        with sqlite3.connect(path) as db:
            assert db.execute("PRAGMA quick_check").fetchone()[0]=="ok"
            markers=db.execute("SELECT source,version FROM seed_imports ORDER BY source").fetchall()
            expected=[(s,version) for s in ("bot","news","nigun","shmil")]
            print("UPGRADE_ARCHIVE_MARKERS",json.dumps({"expected":expected,"actual":markers}),flush=True)
            assert markers==expected, "Actual installed generation does not match packaged catalog"
            assert db.execute("SELECT size,duration_ms FROM catalog_file_info WHERE id=?",(SENTINEL,)).fetchone()==(123456,123000)
            assert db.execute("SELECT count(*) FROM items WHERE id=?",(SENTINEL,)).fetchone()[0]==1
            if check_alias:
                bot=bot_fixture(apk)
                assert db.execute("SELECT count(*) FROM items WHERE source='bot' AND id=?",(BOT_ALIAS,)).fetchone()[0]==0
                assert db.execute("SELECT canonical_id FROM catalog_bot_serial_aliases WHERE old_id=? AND drive_id=?",(BOT_ALIAS,bot["driveId"])).fetchone()==(bot["id"],)
                assert db.execute("SELECT size,duration_ms,observed_md5 FROM catalog_file_info WHERE source='bot' AND id=?",(bot["id"],)).fetchone()==(bot["size"],bot["durationMs"] or BOT_DURATION,bot["observedMd5"])
                assert db.execute("SELECT count(*) FROM items WHERE source='bot' AND id=?",(BOT_OTHER,)).fetchone()[0]==1
                print("BOT_SERIAL_MIGRATION canonical="+bot["id"]+" old-alias-absent distinct-file-retained exact-measurement-retained")
            total=db.execute("SELECT count(*) FROM items").fetchone()[0]
            assert total>=25835
            delta=db.execute("SELECT count(*) FROM catalog_local_items").fetchone()[0]
            print("UPGRADE_LOCAL_DELTA",delta,"of",total,flush=True)
            assert delta < total//4,("Unchanged seed rows must not become local observations",delta,total)
            assert db.execute("SELECT count(*) FROM catalog_local_items WHERE id=?",(SENTINEL,)).fetchone()[0]==1
            assert db.execute("PRAGMA freelist_count").fetchone()[0]<2048
        assert path.stat().st_size < packaged+8*1024*1024,(path.stat().st_size,packaged)
        files=adb("shell","ls","-1",BASE+"/databases",BASE+"/cache")
        assert not any(s.startswith(("catalog-upgrade-","ready-archive-","catalog-replacement-")) for s in files.splitlines()),files
        print("UPGRADE_NEW_ARCHIVE bytes",path.stat().st_size,"packaged",packaged,"marker",version)
if __name__=="__main__":
    if sys.argv[1]=="seed":
        seed(sys.argv[2],sys.argv[3] if len(sys.argv)>3 else None)
    else:
        verify(sys.argv[2],len(sys.argv)>3 and sys.argv[3]=="--bot-alias")
