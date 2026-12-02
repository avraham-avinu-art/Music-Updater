#!/usr/bin/env python3
"""Seed and verify real app preferences, one delivery and a saved file on a disposable test emulator."""
import hashlib
import json
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import time
from xml.etree import ElementTree as ET

PACKAGE = "com.musicupdater.app"
DATA = "/data/user/0/" + PACKAGE
DB = DATA + "/databases/music-updater.db"
PREF = DATA + "/shared_prefs/settings.xml"
PAYLOAD = b"Music Updater upgrade fixture\x00\x01"
MEDIA = DATA + "/files/upgrade-verification.bin"

def adb(*args):
    return subprocess.check_output(["adb", *map(str,args)], text=True).strip()

def exists(path):
    return subprocess.run(["adb","shell","test","-f",path]).returncode == 0

def stage(mode):
    adb("root")
    adb("wait-for-device")
    assert adb("shell","id","-u") == "0", "Test requires a disposable userdebug emulator"
    adb("shell","am","force-stop",PACKAGE)
    owner=adb("shell","stat","-c","%u:%g",DATA)
    with tempfile.TemporaryDirectory() as td:
        local=Path(td); dbfile=local/"music-updater.db"
        for suffix in ("","-wal"):
            if exists(DB+suffix): adb("pull",DB+suffix,str(dbfile)+suffix)
        assert dbfile.is_file(), "Old installation must open its production database first"
        pref=local/"settings.xml"
        if exists(PREF): adb("pull",PREF,pref); root=ET.parse(pref).getroot()
        else: root=ET.Element("map")
        elem=root.find("./string[@name='json']")
        if elem is None: elem=ET.SubElement(root,"string",name="json")
        prefs=json.loads(elem.text or "{}")
        connection=sqlite3.connect(dbfile)
        try:
            if mode=="seed":
                prefs.update(theme="dim",excludedTitleWords=["upgrade-marker"],autoEnabled=False)
                elem.text=json.dumps(prefs,ensure_ascii=False)
                ET.ElementTree(root).write(pref,encoding="UTF-8",xml_declaration=True)
                song=dict(id="upgrade-audit",source="news",title="Upgrade archive",artist="Fixture",url="https://example.test/fixture.wav")
                connection.execute("INSERT INTO download_history(song_id,remote_identity,song_json,metadata_json,original_uri,original_name,downloaded_at,size) VALUES(?,?,?,?,?,?,?,?)",
                                 (song["id"],song["url"],json.dumps(song),"{}",MEDIA,"upgrade-verification.bin",123456789,len(PAYLOAD)))
                connection.commit()
                connection.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                connection.execute("PRAGMA journal_mode=DELETE")
            else:
                assert prefs["theme"]=="dim" and prefs["excludedTitleWords"]==["upgrade-marker"], prefs
                rows=connection.execute("SELECT size,original_uri,song_json FROM download_history WHERE song_id='upgrade-audit'").fetchall()
                assert len(rows)==1 and rows[0][:2]==(len(PAYLOAD),MEDIA) and json.loads(rows[0][2])["title"]=="Upgrade archive",rows
        finally: connection.close()
        media=local/"fixture.bin"
        if mode=="seed":
            media.write_bytes(PAYLOAD)
            adb("shell","mkdir","-p",DATA+"/shared_prefs",DATA+"/files")
            adb("shell","rm","-f",DB+"-wal",DB+"-shm")
            for source,dest in [(dbfile,DB),(pref,PREF),(media,MEDIA)]:
                adb("push",source,dest); adb("shell","chown",owner,dest)
                adb("shell","chmod","600",dest); adb("shell","restorecon",dest)
        else:
            adb("pull",MEDIA,media)
            assert media.read_bytes()==PAYLOAD
            print("UPGRADE-DATA PASS: settings, download history and saved bytes", hashlib.sha256(PAYLOAD).hexdigest())

def pair():
    m=json.loads(Path("releases/manifest.json").read_text())
    for release,mode in [(m["previousRelease"],"seed"),(m,"verify")]:
        apk=Path(release["apkPath"]);assert hashlib.sha256(apk.read_bytes()).hexdigest()==release["apkSha256"]
        result=adb("install",*(["-r"] if mode=="verify" else []),apk)
        assert "Success" in result, result
        assert "versionCode="+str(release["versionCode"])+" " in adb("shell","dumpsys","package",PACKAGE)
        assert "Status: ok" in adb("shell","am","start","-W","-n",PACKAGE+"/.MainActivity")
        time.sleep(4)
        stage(mode)
    assert "Success" in adb("uninstall",PACKAGE)

if __name__=="__main__":
    if sys.argv[1]=="pair": pair()
    elif sys.argv[1] in ("seed","verify"): stage(sys.argv[1])
    else: raise ValueError("Unknown test stage")
