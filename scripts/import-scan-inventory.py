#!/usr/bin/env python3
"""Merge measurements from the approved daily scan into the exact APK inputs.

Only public identities in the current live catalog or the previously committed
inventory can be updated. Preserve known historical identities and retain
valid measurements across failed/provider-deferred scans.
"""
import argparse
import collections
import datetime
import gzip
import hashlib
import json
import pathlib
import re
import time
import urllib.parse
import runpy
import tempfile
import unittest
from zoneinfo import ZoneInfo

REC = runpy.run_path(str(pathlib.Path(__file__).with_name("recover-file-inventory.py")))
key = REC["key"]
load_gzip = REC["load_gzip"]
merge = REC["merge"]

def hold_bot_upload_dates(scan):
    # A public Drive upload day is not necessarily the publication day.
    # Preserve the original evidence in the scan branch; strip only candidate
    # Bot dates from the APK input until the user has reviewed the distribution.
    clean=[]
    for row in scan.get("observations",[]):
        if row.get("source")=="bot" and row.get("dateKind")=="drive-created":
            row=dict(row)
            for field in ("date","dateKind","datePrecision","createdDayISO"):
                row.pop(field,None)
            evidence=dict(row.get("fieldEvidence",{}))
            evidence.pop("date",None)
            if evidence:row["fieldEvidence"]=evidence
            else:row.pop("fieldEvidence",None)
        if REC["valid_observation"](row):clean.append(row)
    return {**scan,"observations":clean}

def combine(snapshot, base, scan):
    catalog = snapshot["items"]
    # The historical package can include known observations absent from the
    # current live feed. They must never disappear merely because of a refresh.
    known = catalog + base.get("observations", []) + base.get("attempts", [])
    result = merge(known, [base, hold_bot_upload_dates(scan)])
    by_key = {key(row): row for row in result["observations"]}
    for old in base.get("observations", []):
        if not REC["valid_observation"](old) or not REC["valid_time"](old):
            raise ValueError("Committed inventory contains an invalid observation")
        new = by_key.get(key(old))
        if new is None:
            raise ValueError("Previously verified identity disappeared")
        changed = any(old.get(field) and new.get(field) and
                      str(old[field]).lower() != str(new[field]).lower()
                      for field in ("size", "md5"))
        for field in ("size", "durationMs", "md5", "bitrateKbps",
                      "sampleRateHz", "channels", "codec"):
            if old.get(field) and not new.get(field) and not changed:
                raise ValueError("Lost compatible previously verified " + field)
    result["observations"].sort(key=key)
    result["attempts"].sort(key=key)
    return result

def drive_identity(url):
    p=urllib.parse.urlsplit(url)
    if p.scheme!="https" or p.hostname not in ("drive.google.com","drive.usercontent.google.com","docs.google.com") or p.username or p.password or p.port not in (None,443):
        return None
    q=urllib.parse.parse_qs(p.query)
    ids=q.get("id",[])
    match=re.fullmatch(r"/file/d/([A-Za-z0-9_-]{10,200})(?:/view)?/?",p.path)
    if match:
        if ids and ids!=[match[1]]:return None
        ids=[match[1]]
    if len(ids)!=1 or not re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ids[0]):return None
    return ids[0]

def integrate_drive_metadata(snapshot, inventory, stage):
    rows={key(r):r for r in snapshot["items"]}
    observations={key(r):r for r in inventory["observations"]}
    attempts={key(r):r for r in inventory["attempts"]}
    stats=collections.Counter()
    for record in stage.get("records",[]):
        k=key(record)
        row=rows.get(k)
        if row is None or record.get("metadataVerified") is not True or record.get("contentConflict") or record.get("method")!="drive-api-metadata" or not REC["valid_time"](record):
            stats["notVerified"]+=1;continue
        fid=drive_identity(row["url"]) or drive_identity(attempts.get(k,{}).get("driveMetadataUrl",""))
        if not fid or fid!=record.get("driveFileId") or (row.get("driveId") and row["driveId"]!=fid):
            stats["identityMismatch"]+=1;continue
        old=observations.get(k,{})
        size=record.get("size",0)
        date=record.get("date",0)
        md5=record.get("md5","")
        if type(size) is not int or not 0<=size<=64*1024**3 or type(date) is not int or not 0<=date<=min(int(time.time()*1000)+300000,record["checkedAt"]+300000):
            stats["invalidValue"]+=1;continue
        if md5 and (not isinstance(md5,str) or not re.fullmatch(r"[a-fA-F0-9]{32}",md5)):
            stats["invalidChecksum"]+=1;continue
        if (size and old.get("size") and size!=old["size"]) or (md5 and old.get("md5") and md5.lower()!=old["md5"].lower()):
            stats["conflict"]+=1;continue
        if row.get('source')=='bot' and date:
            stats['botUploadDateHeldForReview']+=1
            date=0
        if not size and not date:continue
        value={**old,**dict(zip(("source","id","url","revision"),k))}
        value["checkedAt"]=max(old.get("checkedAt",0),record["checkedAt"])
        if "method" not in value:value["method"]="provider-catalog-metadata"
        evidence=dict(old.get("fieldEvidence",{}))
        if size and not old.get("size"):
            value["size"]=size
            evidence["size"]=[size,"provider-catalog-metadata",record["checkedAt"]]
            stats["newSize"]+=1
        if date:
            value["date"]=date;value["dateKind"]="drive-created"
            evidence["date"]=[date,"provider-catalog-metadata",record["checkedAt"]]
            stats["createdDate"]+=1
            stats["date_"+row["source"]]+=1
        if md5 and not old.get("md5"):value["md5"]=md5
        value["fieldEvidence"]=evidence
        if record.get("providerDurationMs"):stats["unverifiedDurationCandidate"]+=1
        if not REC["valid_observation"](value):raise ValueError("Invalid integrated metadata")
        observations[k]=value
    inventory["observations"]=sorted(observations.values(),key=key)
    return dict(stats)

def audit_bot_upload_dates(snapshot, scan, stage=None):
    """Aggregate candidate upload dates without assigning them to publication."""
    rows={key(r):r for r in snapshot["items"]}
    attempts={key(r):r for r in scan.get("attempts",[])}
    candidates={}
    for record in scan.get("observations",[]):
        k=key(record)
        d=record.get("date",0)
        ev=record.get("fieldEvidence",{}).get("date")
        if (k in rows and record.get("source")=="bot" and record.get("dateKind")=="drive-created"
                and REC["valid_time"](record) and type(d) is int and 0<d<=record["checkedAt"]+300000
                and isinstance(ev,list) and len(ev)==3 and ev[0]==d and ev[1]=="provider-catalog-metadata"
                and type(ev[2]) is int and 0<ev[2]<=record["checkedAt"]):
            candidates[k]=d
    for record in (stage or {}).get("records",[]):
        k=key(record);row=rows.get(k)
        if not row or row.get("source")!="bot" or not REC["valid_time"](record):continue
        fid=drive_identity(row["url"]) or drive_identity(attempts.get(k,{}).get("driveMetadataUrl",""))
        d=record.get("date",0)
        if (fid and fid==record.get("driveFileId") and record.get("metadataVerified") is True
                and not record.get("contentConflict") and record.get("method")=="drive-api-metadata"
                and type(d) is int and 0<d<=record["checkedAt"]+300000):
            if k not in candidates:candidates[k]=d
    zone=ZoneInfo("Asia/Jerusalem")
    def day(ms):return datetime.datetime.fromtimestamp(ms/1000,zone).date()
    groups=collections.defaultdict(collections.Counter)
    days=collections.defaultdict(collections.Counter)
    months=collections.defaultdict(collections.Counter)
    refs=collections.defaultdict(set)
    for row in rows.values():
        fid=drive_identity(row.get("url",""))
        d=row.get("date",0)
        if row.get("source")!="bot" and fid and row.get("dateKind")=="publication" and type(d) is int and d>0:
            refs[fid].add(day(d))
    for k,row in rows.items():
        if row.get("source")!="bot":continue
        d=row.get("date",0)
        group="unassigned" if not (row.get("archiveMonthId") or row.get("archiveMonthLabel") or d) else "assigned"
        groups[group]["total"]+=1
        if k not in candidates:continue
        upload=candidates[k];uploaded=day(upload)
        groups[group]["withUploadDate"]+=1
        days[group][uploaded.isoformat()]+=1;months[group][uploaded.isoformat()[:7]]+=1
        if type(d) is int and d>0:
            end=row.get("dateEnd",0)
            last=max(d,end) if type(end) is int else d
            groups[group]["insideExistingDateRange" if day(d)<=uploaded<=day(last) else "outsideExistingDateRange"]+=1
        fid=drive_identity(row.get("url","")) or drive_identity(attempts.get(k,{}).get("driveMetadataUrl",""))
        if fid in refs:
            groups[group]["sameDriveFilePublicationDayMatch" if uploaded in refs[fid] else "sameDriveFilePublicationDayMismatch"]+=1
    return {"policy":"hold-bot-upload-dates-for-review","candidateDates":len(candidates),
            "byAssignment":{g:dict(v) for g,v in groups.items()},
            "byDay":{g:dict(sorted(v.items())) for g,v in days.items()},
            "byMonth":{g:dict(sorted(v.items())) for g,v in months.items()},
            "largestDayClusters":{g:[{"day":d,"count":n} for d,n in v.most_common(20)] for g,v in days.items()}}

def digest(raw):
    return hashlib.sha256(raw).hexdigest()

def main():
    p = argparse.ArgumentParser()
    p.add_argument("--snapshot", type=pathlib.Path)
    p.add_argument("--inventory", type=pathlib.Path)
    p.add_argument("--scan", type=pathlib.Path)
    p.add_argument("--report", type=pathlib.Path)
    p.add_argument("--drive-metadata", type=pathlib.Path)
    p.add_argument("--self-test", action="store_true")
    a = p.parse_args()
    if a.self_test:
        unittest.main(argv=["merge-scan-inventory"], exit=True)
    if not all((a.snapshot, a.inventory, a.scan, a.report)):
        p.error("snapshot, inventory, scan and report are required")
    snapshot = json.loads(gzip.decompress(a.snapshot.read_bytes()))
    base_raw, scan_raw = a.inventory.read_bytes(), a.scan.read_bytes()
    base, scan = load_gzip(base_raw), load_gzip(scan_raw)
    result = combine(snapshot, base, scan)
    drive_report={}
    stage=None
    if a.drive_metadata and a.drive_metadata.is_file():
        stage_raw=a.drive_metadata.read_bytes()
        stage=load_gzip(stage_raw)
        drive_report=integrate_drive_metadata(snapshot,result,stage)
        drive_report["inputSha256"]=digest(stage_raw)
    raw = gzip.compress(json.dumps(result, ensure_ascii=False, separators=(",", ":"),
                                    sort_keys=True).encode("utf-8"), compresslevel=9, mtime=0)
    report = {"baseSha256": digest(base_raw), "scanSha256": digest(scan_raw),
              "mergedSha256": digest(raw), "baseObservations": len(base["observations"]),
              "scanObservations": len(scan["observations"]),
              "mergedObservations": len(result["observations"]),
              "driveMetadata": drive_report,
              "botUploadDateReview":audit_bot_upload_dates(snapshot,scan,stage),
              "observationsBySource": dict(collections.Counter(r["source"] for r in result["observations"]))}
    temp = a.inventory.with_suffix(".incoming")
    temp.write_bytes(raw)
    temp.replace(a.inventory)
    a.report.parent.mkdir(parents=True, exist_ok=True)
    a.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(json.dumps(report, sort_keys=True))

class Tests(unittest.TestCase):
    def row(self, **kw):
        return dict({"source": "bot", "id": "a", "url": "https://example.invalid/a",
                     "revision": "", "checkedAt": 10, "size": 1000, "durationMs": 8000,
                     "md5": "", "method": "verified-audio-header"}, **kw)
    def inv(self, *rows):
        return {"version": 1, "observations": list(rows), "attempts": []}
    def test_preserves_historical_fields_and_rejects_unknown_identity(self):
        old = self.row()
        historical = self.row(id="historical", url="https://example.invalid/historical")
        scan = self.inv(self.row(checkedAt=20, durationMs=0),
                        self.row(id="unknown", url="https://example.invalid/unknown"))
        result = combine({"items": [old]}, self.inv(old, historical), scan)
        self.assertEqual([x["id"] for x in result["observations"]], ["a", "historical"])
        self.assertEqual(result["observations"][0]["durationMs"], 8000)
    def test_retains_verified_new_measurement(self):
        old = self.row(durationMs=0)
        scan = self.inv(self.row(checkedAt=20, durationMs=10000))
        result = combine({"items": [old]}, self.inv(old), scan)
        self.assertEqual(result["observations"][0]["durationMs"], 10000)
    def test_drive_date_only_and_unverified_duration(self):
        row=self.row(source="news",url="https://drive.google.com/file/d/abcdefghij/view",size=0,durationMs=0)
        result=self.inv()
        record={**row,"method":"drive-api-metadata","driveFileId":"abcdefghij",
                "metadataVerified":True,"date":10,"providerDurationMs":3456}
        report=integrate_drive_metadata({"items":[row]},result,{"records":[record]})
        self.assertEqual(report["createdDate"],1)
        self.assertEqual(result["observations"][0]["date"],10)
        self.assertEqual(result["observations"][0]["dateKind"],"drive-created")
        self.assertFalse(result["observations"][0].get("durationMs"))
        self.assertEqual(report["unverifiedDurationCandidate"],1)
        self.assertTrue(REC["valid_observation"](result["observations"][0]))
    def test_drive_mismatched_identity_or_size_is_not_imported(self):
        row=self.row(url="https://drive.google.com/file/d/abcdefghij/view")
        result=self.inv(row)
        record={**row,"method":"drive-api-metadata","metadataVerified":True,"driveFileId":"wrong","date":10}
        self.assertEqual(integrate_drive_metadata({"items":[row]},result,{"records":[record]})["identityMismatch"],1)
        record.update(driveFileId="abcdefghij",size=2000)
        self.assertEqual(integrate_drive_metadata({"items":[row]},result,{"records":[record]})["conflict"],1)
        self.assertNotIn("date",result["observations"][0])
    def test_bot_upload_date_is_audited_not_published(self):
        row=self.row(url="https://drive.google.com/file/d/abcdefghij/view",size=0,durationMs=0,date=0)
        stamp=1735689600000;checked=stamp+1000
        candidate={**row,"size":321,"durationMs":4500,"date":stamp,"dateKind":"drive-created","datePrecision":"day",
                   "checkedAt":checked,"method":"public-drive-viewer",
                   "fieldEvidence":{"date":[stamp,"provider-catalog-metadata",checked]}}
        scan=self.inv(candidate)
        out=combine({"items":[row]},self.inv(),scan)["observations"][0]
        self.assertEqual(out["size"],321)
        self.assertEqual(out["durationMs"],4500)
        self.assertNotIn("date",out)
        self.assertNotIn("date",out.get("fieldEvidence",{}))
        self.assertEqual(scan["observations"][0]["date"],stamp)
        report=audit_bot_upload_dates({"items":[row]},scan)
        self.assertEqual(report["byAssignment"]["unassigned"]["withUploadDate"],1)
        self.assertEqual(report["byDay"]["unassigned"],{"2025-01-01":1})
    def test_bot_stage_date_is_held_but_size_imported(self):
        row=self.row(url="https://drive.google.com/file/d/abcdefghij/view",size=0,durationMs=0)
        result=self.inv()
        record={**row,"size":123,"method":"drive-api-metadata","driveFileId":"abcdefghij","metadataVerified":True,"date":10}
        report=integrate_drive_metadata({"items":[row]},result,{"records":[record]})
        self.assertEqual(report["botUploadDateHeldForReview"],1)
        self.assertEqual(result["observations"][0]["size"],123)
        self.assertNotIn("date",result["observations"][0])
    def test_changed_file_does_not_inherit_obsolete_duration(self):
        old = self.row()
        scan = self.inv(self.row(checkedAt=20, size=2000, durationMs=0))
        result = combine({"items": [old]}, self.inv(old), scan)
        self.assertEqual(result["observations"][0]["size"], 2000)
        self.assertEqual(result["observations"][0]["durationMs"], 0)

if __name__ == "__main__":
    main()
