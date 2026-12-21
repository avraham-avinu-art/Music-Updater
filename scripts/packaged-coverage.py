"""Audit the deliverable and reject loss of a compatible measured field."""
import collections
import datetime as dt
from zoneinfo import ZoneInfo
import gzip
import json
import runpy
import re
import subprocess
import sqlite3
import sys
import tempfile
import zipfile
from pathlib import Path

fields = ("title", "artist", "album", "date", "dateKind", "url", "type",
          "size", "durationMs", "bitrateKbps", "sampleRateHz", "channels", "codec", "md5")
counts = collections.defaultdict(collections.Counter)
seed = Path("catalog-seed/file-details-20261203.json.gz")
with gzip.open(seed) as stream:
    inventory = {(r["source"], r["id"], r["url"], r.get("revision", "")): r
                 for r in json.load(stream)["observations"]}
def file_identity(r):
    return (r["source"], r["id"], r["url"], r.get("revision", ""))

prior_bytes = subprocess.check_output(["git", "show", "HEAD:" + seed.as_posix()])
prior = {file_identity(r): r for r in json.loads(gzip.decompress(prior_bytes))["observations"]}
def exact_day(r):
    if r.get("dateKind") in (None,"unknown","archive-month") or not r.get("date"):return None
    zone=ZoneInfo("Asia/Jerusalem")
    day=dt.datetime.fromtimestamp(r["date"]/1000,zone).date()
    if r.get("dateEnd") and dt.datetime.fromtimestamp(r["dateEnd"]/1000,zone).date()!=day:return None
    return day
def date_rank(r):
    if not exact_day(r):return 0
    return {"source-modified":1,"external-release":1,"drive-created":2,"archive-arrival":2,"user-approved":3}.get(r.get("dateKind"),4)
def evidence_time(r,field,fallback=0):
    rec=(r.get("fileEvidence") or r.get("fieldEvidence") or {}).get(field)
    if isinstance(rec,list) and len(rec)==3 and rec[0]==r.get(field) and rec[1] and type(rec[2]) is int and rec[2]>0:
        return rec[2]
    return fallback

reviewed=runpy.run_path("scripts/catalog-review-policy.py")
excluded=reviewed["excluded"]
with gzip.open("catalog-seed/verified-live.json.gz") as stream:
    raw_live=json.load(stream)["items"]
    live_rows={}
    for record in raw_live:
        if excluded(record):continue
        # Only the exact malformed Drive URL produced by the old importer
        # can migrate to the same serial's public page. Verify identity below.
        tag=record.get("driveId","")
        if (record["source"]=="bot" and re.fullmatch("[a-f0-9]{32}",tag)
                and re.fullmatch("s:[0-9]+",record["id"])
                and record["url"]==f"https://drive.usercontent.google.com/download?id={tag}&export=download&confirm=t"):
            record=dict(record,url=f"https://shir-bot.ze-kal.top/song/{record['id'][2:]}/",botIdentity=tag)
        live_rows[file_identity(record)]=record
with gzip.open(seed.with_name("shirbot-measurements.json.gz")) as stream:
    bot_facts=json.load(stream)
with gzip.open(seed.with_name("shirbot-identities.json.gz")) as stream:
    bindings=json.load(stream)

baseline=seed.with_name("recording-baseline.json.gz")
if not baseline.exists():baseline=seed.with_name("verified-live.json.gz")
with gzip.open(baseline) as stream:
    known={file_identity(r):r for r in json.load(stream)["items"]}

known_bot={r["id"]:r for r in known.values() if r["source"]=="bot"}

def direct_duration(row, live, prior_time):
    if not live:return False
    original=known.get(file_identity(live),{})
    if live["source"]=="bot" and not original:
        bound=bindings.get(live["id"])
        prior=known_bot.get(live["id"],{})
        if (bound and prior.get("driveId")==bound[0] and row.get("botIdentity")==bound[1]
                and (live.get("botIdentity")==bound[1] or live.get("botRevision")==bound[2])):
            original=prior
    current=live.get("fileEvidence",{}).get("durationMs",[0,""])
    proof=row.get("fileEvidence",{}).get("durationMs",[0,""])
    inferred=current[1]=="provider-catalog-metadata" or current[1].startswith("external-audio-")
    if (inferred and proof==original.get("fileEvidence",{}).get("durationMs")
            and proof[0]==row.get("durationMs")==original.get("durationMs") and evidence_time(row,"durationMs")
            and proof[1] in ("whole-audio-packets","full-decoded-audio","verified-audio-header","audio-container-header","audio-header","inline-media-player")
            and not (row.get("size") and original.get("size") and row["size"]!=original["size"])):return True
    if not live or live["source"]!="bot":return False
    identity=row.get("botIdentity")
    binding=bindings.get(live["id"])
    bound=binding and binding[1]==identity and (binding[0]==(live.get("botArchiveKey") or live.get("driveId")) or
        (binding[2]==live.get("botRevision") and (live.get("botArchiveKey") or live.get("driveId"))=="shirbot_row_"+live["id"][2:]))
    if not identity or (identity!=live.get("botIdentity") and not bound):return False
    fact=bot_facts.get(identity,{})
    return (fact.get("identity")==identity and (fact.get("time",0)>prior_time or inferred)
            and fact.get("size")==row.get("size") and fact.get("duration",0)>0
            and fact["duration"]==row.get("durationMs")
            and evidence_time(row,"durationMs")==fact["time"]
            and fact.get("method","verified-audio-header") in ("verified-audio-header","full-decoded-audio"))

unverified_live=set(live_rows)
canonical_audit=collections.Counter()
changes = collections.defaultdict(collections.Counter)
remaining = set(prior)
with tempfile.TemporaryDirectory() as temp, zipfile.ZipFile(sys.argv[1]) as apk:
    path = Path(temp, "catalog.db")
    path.write_bytes(apk.read("assets/catalog-ready-20261203.db"))
    db = sqlite3.connect(path)
    if db.execute("pragma quick_check").fetchone() != ("ok",):
        raise ValueError("Invalid packaged SQLite database")
    for source, identity, item, url, revision, size, published, duration, md5 in db.execute("""
        SELECT i.source,i.id,i.item,f.url,f.revision,f.size,f.estimate,f.duration_ms,f.observed_md5
        FROM items i LEFT JOIN catalog_file_info f USING(source,id)"""):
        row = json.loads(item)
        if excluded(row):raise ValueError(f"Reviewed excluded row returned to APK: {source}/{identity}")
        key = (source, identity, row.get("url", ""), row.get("revision", ""))
        if (url, revision) == key[2:]:
            if published:row["sizeEstimate"]=published
            for field, value in (("size", size), ("durationMs", duration), ("md5", md5)):
                if value:
                    row[field] = value
        expected = inventory.get(key, {})
        live_row=live_rows.get(key)
        if live_row is not None:
            if live_row.get("botIdentity") and row.get("botIdentity")!=live_row["botIdentity"]:
                raise ValueError(f"Changed ShirBot identity for {identity}")
            unverified_live.discard(key)
            if any(row.get(f) for f in ("driveUploadDate","driveUploadDatePrecision","driveUploadDateNeedsReview","audioReleaseDay","youtubePublishedDay")):
                raise ValueError(f"Alternative date persisted in APK: {source}/{identity}")
            if (source=="bot" and not live_row.get("archiveMonthId") and not live_row.get("archiveMonthLabel")
                    and (row.get("date") or row.get("dateEnd") or row.get("dateKind","unknown")!="unknown")):
                raise ValueError(f"Unassigned ShirBot date restored in APK: {identity}")
            if exact_day(live_row):
                if date_rank(row)<date_rank(live_row) or (date_rank(row)==date_rank(live_row) and exact_day(row)!=exact_day(live_row)):
                    raise ValueError(f"Lost canonical catalog date for {source}/{identity}")
                canonical_audit["exactDaysChecked"]+=1
                if live_row.get("dateKind")=="user-approved":canonical_audit["userApprovedDaysChecked"]+=1
            if live_row.get("durationMs") and not expected.get("durationMs"):
                if row.get("durationMs")!=live_row["durationMs"] and not direct_duration(row,live_row,evidence_time(live_row,"durationMs")):
                    raise ValueError(f"Lost canonical catalog duration for {source}/{identity}")
                canonical_audit["durationsChecked"]+=1
        remaining.discard(key)
        previous = prior.get(key, {})
        changed_file = any(previous.get(f) and row.get(f) and previous[f] != row[f]
                           for f in ("size", "md5"))
        for field in ("size", "durationMs", "md5", "bitrateKbps", "sampleRateHz", "channels", "codec"):
            if row.get(field) and not previous.get(field):
                changes[source]["added_" + field] += 1
            if previous.get(field) and not row.get(field):
                if not changed_file:
                    raise ValueError(f"Lost retained {field} for {source}/{identity}")
                changes[source]["lost_on_changed_file_" + field] += 1
        for field in ("size", "durationMs", "md5", "bitrateKbps", "sampleRateHz", "channels", "codec"):
            if expected.get(field) and not row.get(field):
                raise ValueError(f"Lost verified {field} for {source}/{identity}")
            if field in ("size", "durationMs", "md5") and expected.get(field) and row.get(field) != expected[field]:
                # Require exact newer canonical evidence, not merely any
                # nonzero value. Preserve all other strict comparisons.
                prior_time=evidence_time(expected,field,expected.get("checkedAt",0))
                canonical_time=evidence_time(live_row or {},field)
                newer=(field=="durationMs" and live_row is not None
                    and row.get(field)==live_row.get(field)
                    and canonical_time>prior_time
                    and evidence_time(row,field)==canonical_time)
                if not newer and not (field=="durationMs" and direct_duration(row,live_row,prior_time)):
                    raise ValueError(f"Packaged {field} differs from exact verified value for {source}/{identity}; inventory={expected.get(field)} packaged={row.get(field)} canonical={(live_row or {}).get(field)}")
                canonical_audit["newerCanonicalDurationsChecked"]+=1
        row["type"] = row.get("mime", "audio/mpeg")
        counter = counts[source]
        counter["rows"] += 1
        for field in ("size", "durationMs", "bitrateKbps", "sampleRateHz", "channels"):
            record = row.get("fileEvidence", {}).get(field)
            if record:
                if len(record)!=3 or record[0]!=row.get(field) or not record[1] or record[2]<=0:
                    raise ValueError(f"Invalid field provenance for {source}/{identity}/{field}")
                counter[field + "_with_provenance"] += 1
        for field in fields:
            counter[field] += int(bool(row.get(field) or (field=="size" and row.get("sizeEstimate"))))
        counter["exactSize"]+=int(bool(row.get("size")))
        counter["publishedSizeOnly"]+=int(not row.get("size") and bool(row.get("sizeEstimate")))
    with gzip.open("catalog-seed/verified-live.json.gz") as stream:
        live={(r["source"],r["id"]) for r in json.load(stream)["items"] if not excluded(r)}
    if unverified_live:raise ValueError(f"Missing {len(unverified_live)} exact current catalog file identities in APK")
    packaged=set(db.execute("SELECT source,id FROM items"))
    if live-packaged:raise ValueError(f"Missing {len(live-packaged)} refreshed catalog identities in APK")
    next_number=db.execute("SELECT next FROM catalog_duplicate_counter WHERE id=1").fetchone()
    high=db.execute("SELECT max(max(number,smart_group,exact_group)) FROM catalog_duplicate_index").fetchone()[0]
    if not next_number or next_number[0]<=high:
        raise ValueError("Live duplicate IDs overlap packaged groups")
    # Every shipped row, even a singleton, must be classified on the build
    # host. Reject incomplete group membership or orphan candidate keys.
    generation = apk.read("assets/catalog-version.txt").decode("utf-8").strip()
    total, groups, exact_groups = db.execute(
        "SELECT count(*),count(DISTINCT smart_group),count(DISTINCT exact_group) FROM catalog_duplicate_index"
    ).fetchone()
    expected_total = db.execute("SELECT count(*) FROM items").fetchone()[0]
    if total != expected_total:
        raise ValueError(f"Duplicate index incomplete: {total}/{expected_total}")
    if db.execute("SELECT count(*) FROM items i LEFT JOIN catalog_duplicate_index d USING(source,id) WHERE d.id IS NULL").fetchone()[0]:
        raise ValueError("Unclassified catalog identity")
    members = {row[0] for row in db.execute("SELECT number FROM catalog_duplicate_index")}
    associations = 0
    for (packed,) in db.execute("SELECT numbers FROM catalog_duplicate_postings"):
        previous = value = shift = 0
        if not packed:
            raise ValueError("Empty duplicate candidate bucket")
        for byte in packed:
            value |= (byte & 127) << shift
            if byte & 128:
                shift += 7
                if shift >= 35:
                    raise ValueError("Invalid posting varint")
                continue
            previous += value
            if value <= 0 or previous not in members:
                raise ValueError("Invalid or orphan duplicate posting")
            associations += 1
            value = shift = 0
        if shift:
            raise ValueError("Truncated duplicate posting")
    for source, identity, stamp, smart, exact in db.execute(
            "SELECT source,id,stamp,smart_group,exact_group FROM catalog_duplicate_index"):
        if smart <= 0 or exact <= 0 or not stamp.startswith(f"pd:{generation}:{smart}:{exact}:"):
            raise ValueError(f"Invalid duplicate stamp: {source}/{identity}")
    duplicate_audit = {"classified_rows": total, "smart_groups": groups,
                       "smart_alternatives": total - groups, "exact_groups": exact_groups,
                       "exact_alternatives": total - exact_groups,
                       "candidate_keys": associations,
                       "candidate_buckets": db.execute("SELECT count(*) FROM catalog_duplicate_postings").fetchone()[0],
                       "archive_bytes": path.stat().st_size,
                       "archive_compressed_bytes": apk.getinfo("assets/catalog-ready-20261203.db").compress_size}
    db.close()
for source, *_ in remaining:
    changes[source]["previous_identity_or_revision_absent"] += 1
print(json.dumps({"coverage": counts, "changes_from_committed_inventory": changes, "duplicate_index": duplicate_audit, "canonical_catalog_audit":canonical_audit,"reviewedExcludedInputRows":sum(excluded(r) for r in raw_live)},
                 indent=2, sort_keys=True))
