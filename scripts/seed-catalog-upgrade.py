#!/usr/bin/env python3
"""Actual old APK catalog -> bloated prior archive -> offline upgrade audit."""
import json, pathlib, sqlite3, subprocess, sys, tempfile, zipfile
PKG="com.musicupdater.app"
BASE="/data/user/0/"+PKG
DB=BASE+"/databases/search-archive.db"
ASSET="assets/catalog-ready-20261203.db"
SENTINEL="qa:retained-live-catalog"
def adb(*args):
    return subprocess.check_output(["adb",*map(str,args)],text=True).strip()
def seed(apk):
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
            db.execute("CREATE TABLE obsolete_padding(blob)")
            db.execute("INSERT INTO obsolete_padding VALUES(zeroblob(33554432))")
            db.execute("DROP TABLE obsolete_padding")
        print("UPGRADE_OLD_ARCHIVE bytes",path.stat().st_size)
        adb("shell","mkdir","-p",BASE+"/databases")
        adb("shell","rm","-f",DB+"-wal",DB+"-shm",DB+"-journal")
        adb("push",path,DB);adb("shell","chown",owner,DB);adb("shell","chmod","600",DB);adb("shell","restorecon",DB)
def verify(apk):
    adb("shell","am","force-stop",PKG)
    with tempfile.TemporaryDirectory() as temp:
        path=pathlib.Path(temp)/"current.db"
        adb("pull",DB,path)
        with zipfile.ZipFile(apk) as z:
            version=z.read("assets/catalog-version.txt").decode().strip()
            packaged=z.getinfo(ASSET).file_size
        with sqlite3.connect(path) as db:
            assert db.execute("PRAGMA quick_check").fetchone()[0]=="ok"
            assert db.execute("SELECT count(*) FROM seed_imports WHERE version=?",(version,)).fetchone()[0]==4
            assert db.execute("SELECT size,duration_ms FROM catalog_file_info WHERE id=?",(SENTINEL,)).fetchone()==(123456,123000)
            assert db.execute("SELECT count(*) FROM items WHERE id=?",(SENTINEL,)).fetchone()[0]==1
            assert db.execute("SELECT count(*) FROM items").fetchone()[0]>=25835
            assert db.execute("PRAGMA freelist_count").fetchone()[0]<2048
        assert path.stat().st_size < packaged+8*1024*1024,(path.stat().st_size,packaged)
        files=adb("shell","ls","-1",BASE+"/databases",BASE+"/cache")
        assert not any(s.startswith(("catalog-upgrade-","ready-archive-","catalog-replacement-")) for s in files.splitlines()),files
        print("UPGRADE_NEW_ARCHIVE bytes",path.stat().st_size,"packaged",packaged,"marker",version)
if __name__=="__main__":
    (seed if sys.argv[1]=="seed" else verify)(sys.argv[2])
