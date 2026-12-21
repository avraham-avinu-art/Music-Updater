#!/usr/bin/env python3
"""Cross-catalog metadata recovery without network or media transfer.

Exact storage identity is distinct from matching recording titles.
Only missing fields are emitted. External publication dates are not original
file upload dates. All observations retain their donor identity.
"""
import argparse
import collections
import datetime as dt
import gzip
import hashlib
import json
import pathlib
import re
import unittest
import unicodedata
import urllib.parse
from zoneinfo import ZoneInfo

ZONE=ZoneInfo("Asia/Jerusalem")

SOURCES = ("news", "nigun", "shmil", "bot")
AUDIO_EXT = re.compile(r"\.(mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff|alac)$", re.I)
ARCHIVE_EXT = re.compile(r"\.(zip|rar|7z|tar|gz|tgz|bz2|xz|zst|cab|arj|lzma|lz4|tbz2|txz|tzst)$", re.I)
DRIVE_HOSTS = {"drive.google.com", "drive.usercontent.google.com", "docs.google.com"}
DATE_KINDS = {"publication", "source-upload", "drive-created"}

def key(r):
    return tuple(str(r.get(f) or "") for f in ("source", "id", "url", "revision"))

def valid_ms(x):
    return x if type(x) is int and 0 < x <= 86400000 else 0

def norm(s):
    s = unicodedata.normalize("NFKD", str(s or "")).casefold()
    return " ".join("".join(c if c.isalnum() else "" if unicodedata.category(c).startswith("M") else " " for c in s).split())

def pair(r):
    title = AUDIO_EXT.sub("", str(r.get("title") or r.get("fileName") or "").strip())
    artist = str(r.get("artist") or "").strip()
    if " - " in title:
        a,t = title.split(" - ", 1)
        if not artist or norm(a) == norm(artist): artist,title = a,t
    a,t = norm(artist),norm(title)
    return (a,t) if len(a)>=2 and len(t)>=2 else None

def archive(r):
    mime = str(r.get("mime") or "").split(";")[0].lower()
    return bool(ARCHIVE_EXT.search(str(r.get("fileName") or "")) or ARCHIVE_EXT.search(str(r.get("title") or "")) or ARCHIVE_EXT.search(urllib.parse.unquote(urllib.parse.urlsplit(r.get("url") or "").path)) or mime in {"application/zip","application/x-zip-compressed","application/x-rar-compressed","application/vnd.rar","application/x-7z-compressed","application/gzip","application/x-gzip","application/x-bzip2","application/x-xz","application/zstd","application/x-tar","application/vnd.ms-cab-compressed","application/x-arj","application/x-lzma","application/x-lz4","application/x-compress"})

def drive_id(url):
    try:
        u=urllib.parse.urlsplit(url)
        if u.scheme!="https" or u.hostname not in DRIVE_HOSTS or u.username or u.password or u.port not in (None,443): return None
        ids=urllib.parse.parse_qs(u.query).get("id",[])
        m=re.fullmatch(r"/file/d/([A-Za-z0-9_-]{10,200})(?:/view|/preview)?/?",u.path)
        if m:
            if ids and ids!=[m[1]]: return None
            ids=[m[1]]
        if len(ids)==1 and re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ids[0]): return ids[0]
    except (ValueError,TypeError): pass
    return None

def exact_day(r):
    d=r.get("date",0)
    if type(d) is not int or d<=0 or r.get("dateKind") not in DATE_KINDS: return ""
    try:
        day=dt.datetime.fromtimestamp(d/1000,ZONE).date()
        end=r.get("dateEnd",0)
        if end and dt.datetime.fromtimestamp(end/1000,ZONE).date()!=day:return ""
        return day.isoformat() if dt.date(1900,1,1)<=day<=dt.date.today() else ""
    except (ValueError,OverflowError,OSError): return ""

def identity(r,o):
    # Identical Drive IDs or identical full direct file URL with identical
    # revision may indicate the same stored object. MD5 is tracked separately.
    u=str(r.get("url") or "")
    rev=key(r)[3]
    fid=drive_id(u)
    out=[]
    if fid: out.append(("drive",fid,rev))
    elif u.startswith("https://") and AUDIO_EXT.search(urllib.parse.unquote(urllib.parse.urlsplit(u).path)):
        out.append(("direct",u,rev))
    md5=str(o.get("md5") or r.get("md5") or "").lower()
    if re.fullmatch(r"[a-f0-9]{32}",md5): out.append(("md5",md5,""))
    return out

def collect(rows, inventory):
    observations={key(o):o for o in inventory.get("observations",[])}
    rowmap={key(r):r for r in rows if r.get("source") in SOURCES and r.get("id") and r.get("url")}
    if len(rowmap)!=len(rows): raise ValueError("Unexpected or duplicate catalog identity")
    by_pair=collections.defaultdict(list)
    by_identity=collections.defaultdict(list)
    for k,r in rowmap.items():
        o=observations.get(k,{})
        if archive(r): continue
        if pair(r): by_pair[pair(r)].append(k)
        for i in identity(r,o): by_identity[i].append(k)
    out=[]; stats=collections.defaultdict(collections.Counter)
    for k,r in rowmap.items():
        o=observations.get(k,{})
        c=stats[r["source"]];c["rows"]+=1
        own_dur=valid_ms(o.get("durationMs")) or valid_ms(r.get("durationMs"))
        own_date=exact_day(r) or exact_day(o)
        own_upload=next((exact_day(x) for x in (r,o) if x.get("dateKind") in {"drive-created","source-upload"} and exact_day(x)),"")
        needs_duration=not archive(r) and not own_dur
        needs_date=not own_date
        needs_upload=not own_upload
        c["missingAudioDuration"]+=needs_duration;c["missingExactCatalogDay"]+=needs_date;c["missingOriginalUploadDay"]+=needs_upload
        if not(needs_duration or needs_date or needs_upload):continue
        exact=collections.defaultdict(set)
        for i in identity(r,o):
            for donor in by_identity[i]:
                if donor!=k: exact[donor].add(i[0])
        title=set(by_pair.get(pair(r),[]))-{k} if pair(r) else set()
        if archive(r): title=set()
        ds=[]; dates=[]; uploads=[]
        own_size=o.get("size") or r.get("size") or 0
        for donor in sorted(set(exact)|title):
            dr=rowmap[donor]; do=observations.get(donor,{})
            donor_size=do.get("size") or dr.get("size") or 0
            modes=sorted(exact.get(donor,set()))
            size_conflict=bool(own_size and donor_size and own_size!=donor_size)
            if modes and size_conflict: c["sameIdentitySizeConflict"]+=1;continue
            # Title equality is a candidate, never a proof of file identity.
            match="same-storage-object" if any(m in ("drive","direct") for m in modes) else "same-md5-audio" if "md5" in modes else "exact-artist-title"
            if match=="exact-artist-title" and donor[0]==k[0]:continue
            # A previously inferred external duration is not a new independent vote.
            ev=(dr.get("fileEvidence") or {}).get("durationMs")
            inferred=isinstance(ev,list) and len(ev)==3 and str(ev[1]).startswith("external-audio-")
            dm=valid_ms(do.get("durationMs")) or (0 if inferred else valid_ms(dr.get("durationMs")))
            donor_info={"source":donor[0],"id":donor[1],"url":donor[2],"revision":donor[3],"match":match,"sizeConflict":size_conflict,"sameExactSize":bool(own_size and own_size==donor_size)}
            if needs_duration and dm:
                ev=do.get("fieldEvidence",{}).get("durationMs")
                ds.append({**donor_info,"value":dm,"measurementMethod":ev[1] if isinstance(ev,list) and len(ev)==3 and ev[0]==dm else do.get("method") if valid_ms(do.get("durationMs"))==dm else "catalog-displayed-duration"})
            for item in (dr,do):
                day=exact_day(item); kind=item.get("dateKind")
                if needs_date and day and kind=="publication":dates.append({**donor_info,"value":day,"dateKind":kind})
                if needs_upload and day and kind in {"drive-created","source-upload"} and match=="same-storage-object":
                    uploads.append({**donor_info,"value":day,"dateKind":kind})
        record={**dict(zip(("source","id","url","revision"),k)),"artist":r.get("artist"),"title":r.get("title"),"needsAudioDuration":needs_duration,"needsExactCatalogDay":needs_date,"needsOriginalUploadDay":needs_upload}
        if ds:
            strong=[x for x in ds if x["match"]!="exact-artist-title"]
            group=strong or ds
            vals={x["value"] for x in group}
            record["durationCandidates"]=group
            if len(vals)==1:
                record["candidateAudioDurationMs"]=next(iter(vals))
                record["audioConfidence"]="same-identity" if strong else "exact-title-candidate"
                c["sameIdentityDuration" if strong else "titleDurationCandidate"]+=1
            else:
                c["durationConflicts"]+=1
        if dates:
            vals={x["value"] for x in dates}
            record["publicationCandidates"]=dates
            if len(vals)==1:
                record["candidatePublicationDay"]=next(iter(vals));c["publicationCandidate"]+=1
            else:c["publicationConflicts"]+=1
        if uploads:
            vals={x["value"] for x in uploads}
            record["uploadCandidates"]=uploads
            if len(vals)==1:
                record["candidateOriginalUploadDay"]=next(iter(vals));c["sameObjectUploadDay"]+=1
            else:c["uploadConflicts"]+=1
        if ds or dates or uploads:out.append(record);c["recordsWithEvidence"]+=1
    return out,stats

class Tests(unittest.TestCase):
    def row(self,source,id,url,**kw):
        return {"source":source,"id":id,"url":url,"revision":"","artist":"Artist","title":"Artist - Title",**kw}
    def test_same_drive(self):
        a=self.row("bot","1","https://drive.google.com/file/d/abcdefghijk/view")
        b=self.row("news","2","https://drive.usercontent.google.com/download?id=abcdefghijk",durationMs=3000)
        rows,counts=collect([a,b],{"observations":[]})
        self.assertEqual(rows[0]["audioConfidence"],"same-identity")
        self.assertEqual(rows[0]["candidateAudioDurationMs"],3000)
    def test_title_only(self):
        a=self.row("bot","1","https://example.test/1.mp3")
        b=self.row("news","2","https://example.test/2.mp3",durationMs=3000)
        rows,counts=collect([a,b],{"observations":[]})
        self.assertEqual(rows[0]["audioConfidence"],"exact-title-candidate")
    def test_title_version_not_collapsed(self):
        a=self.row("bot","1","https://example.test/1.mp3")
        b=self.row("news","2","https://example.test/2.mp3",title="Artist - Title Live",durationMs=3000)
        self.assertFalse(collect([a,b],{"observations":[]})[0])
    def test_conflict(self):
        a=self.row("bot","1","https://example.test/1.mp3")
        b=self.row("news","2","https://example.test/2.mp3",durationMs=3000)
        c=self.row("nigun","3","https://example.test/3.mp3",durationMs=5000)
        r,_=collect([a,b,c],{"observations":[]})
        self.assertNotIn("candidateAudioDurationMs",r[0])
    def test_upload_not_transferred_by_title(self):
        a=self.row("bot","1","https://example.test/1.mp3")
        b=self.row("news","2","https://example.test/2.mp3",date=1609459200000,dateKind="drive-created")
        self.assertFalse(collect([a,b],{"observations":[]})[0])
    def test_does_not_overwrite(self):
        a=self.row("bot","1","https://example.test/1.mp3",durationMs=9000)
        b=self.row("news","2","https://example.test/2.mp3",durationMs=3000)
        self.assertFalse(collect([a,b],{"observations":[]})[0])
    def test_same_local_day_interval(self):
        start=int(dt.datetime(2025,8,1,0,0,tzinfo=ZONE).timestamp()*1000)
        self.assertEqual(exact_day({"date":start,"dateEnd":start+86399000,"dateKind":"publication"}),"2025-08-01")
        self.assertFalse(exact_day({"date":start,"dateEnd":start+86400000,"dateKind":"publication"}))
    def test_inferred_duration_is_not_independent_evidence(self):
        a=self.row("bot","1","https://example.test/1.mp3")
        b=self.row("news","2","https://example.test/2.mp3",durationMs=3000,fileEvidence={"durationMs":[3000,"external-audio-single",1000]})
        self.assertFalse(collect([a,b],{"observations":[]})[0])
        b["fileEvidence"]={}
        self.assertTrue(collect([a,b],{"observations":[]})[0])
    def test_archive(self):
        a=self.row("bot","1","https://example.test/1.zip")
        b=self.row("news","2","https://example.test/2.mp3",durationMs=3000)
        self.assertFalse(collect([a,b],{"observations":[]})[0])

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--catalog",type=pathlib.Path,required=True)
    p.add_argument("--inventory",type=pathlib.Path,required=True)
    p.add_argument("--out",type=pathlib.Path,required=True)
    a=p.parse_args()
    raw=a.catalog.read_bytes();inv=a.inventory.read_bytes()
    snapshot=json.loads(gzip.decompress(raw)); inventory=json.loads(gzip.decompress(inv))
    if inventory.get("version")!=1:raise ValueError("Unsupported inventory")
    records,counts=collect(snapshot["items"],inventory)
    a.out.mkdir(parents=True,exist_ok=True)
    for old in a.out.glob("matches-*.json"):old.unlink()
    parts=[]
    for source in SOURCES:
        rs=[r for r in records if r["source"]==source]
        for i in range(0,len(rs),100):
            f=a.out/f"matches-{source}-{i//100+1:04d}.json"
            f.write_text(json.dumps(rs[i:i+100],ensure_ascii=False,separators=(",",":"))+"\n",encoding="utf-8")
            parts.append({"file":f.name,"rows":len(rs[i:i+100])})
    report={"status":"cross-catalog-evidence-only","catalogSha256":hashlib.sha256(raw).hexdigest(),"inventorySha256":hashlib.sha256(inv).hexdigest(),"counts":counts,"parts":parts,"recordsWithEvidence":len(records),"networkRequests":0,"databaseFieldsModified":0}
    (a.out/"manifest.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps({k:v for k,v in report.items() if k!="parts"},ensure_ascii=False,indent=2))

if __name__=="__main__":
    import sys
    if "--self-test" in sys.argv: unittest.main(argv=[sys.argv[0]])
    else: main()
