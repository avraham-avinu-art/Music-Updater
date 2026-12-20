#!/usr/bin/env python3
"""Apply the user's 2026-12-09 single-value metadata policy.
Raw evidence and disagreements remain in an audit outside the app catalog.
"""
import argparse, collections, datetime as dt, gzip, hashlib, json, pathlib, re, runpy, statistics, time, unittest
from zoneinfo import ZoneInfo

ZONE=ZoneInfo("Asia/Jerusalem")
SOURCES=("news","nigun","shmil","bot")
def key(r):return tuple(str(r.get(f) or "") for f in ("source","id","url","revision"))
def sid(r):return (r.get("source"),r.get("id"))
def read(p):
    b=p.read_bytes()
    return json.loads(gzip.decompress(b) if p.suffix==".gz" else b)
def dump(p,d):
    p.parent.mkdir(parents=True,exist_ok=True)
    p.write_text(json.dumps(d,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
def seconds(ms):
    return max(1,(ms+500)//1000) if type(ms) is int and 0<ms<=86400000 else 0
def clock(raw):
    """Read M:SS:mmm or M:SS.mmm, never reinterpret milliseconds as seconds."""
    s=str(raw).strip()
    m=re.fullmatch(r"(\d{1,4}):([0-5]\d)[:.](\d{3})",s)
    if m:return seconds((int(m[1])*60+int(m[2]))*1000+int(m[3]))
    m=re.fullmatch(r"(?:(\d{1,2}):)?(\d{1,4}):([0-5]\d)",s)
    if m and (not m[1] or int(m[2])<60):return seconds((int(m[1] or 0)*3600+int(m[2])*60+int(m[3]))*1000)
    return 0
def day(s):
    try:
        d=dt.date.fromisoformat(str(s));return d if dt.date(1900,1,1)<=d<=dt.date.today() else None
    except (ValueError,TypeError):return None
def epoch_day(v):
    try:return dt.datetime.fromtimestamp(v/1000,ZONE).date() if type(v) is int and v>0 else None
    except (ValueError,OverflowError,OSError):return None
def stamp(d):return int(dt.datetime.combine(d,dt.time(12),ZONE).timestamp()*1000)
def exact(r):
    d=epoch_day(r.get("date"))
    end=epoch_day(r.get("dateEnd"))
    return d if d and r.get("dateKind") in ("publication","source-upload","drive-created","external-release","user-approved","archive-arrival","drive-modified","drive-modified-day") and (not end or end==d) else None
def rounded_mean(values):return (sum(values)*2+len(values))//(2*len(values))
def cluster(values,limit=5):
    vals=sorted(values)
    groups=[vals[i:j] for i in range(len(vals)) for j in range(i+1,len(vals)+1) if vals[j-1]-vals[i]<=limit]
    best=max(map(len,groups),default=0)
    choices={tuple(g) for g in groups if len(g)==best}
    return list(next(iter(choices))) if len(choices)==1 else []
def audio_vote(candidates):
    # Each independent provider has one vote, even if several catalog entries
    # or storefronts mirror that same provider's metadata.
    by=collections.defaultdict(list)
    for provider,ms in candidates:
        # Compare raw milliseconds. Rounding before matching admits gaps of 5001 ms.
        if provider and seconds(ms):by[provider].append(ms)
    votes=[]
    for vs in by.values():
        if max(vs)-min(vs)<=5000:votes.append(rounded_mean(set(vs)))
    if not votes:return 0,"no-unambiguous-provider"
    if len(votes)<2:return 0,"needs-independent-audio-source"
    value,count=collections.Counter(votes).most_common(1)[0]
    if count*2>len(votes):return seconds(value),"exact-majority"
    if max(votes)-min(votes)<=5000:return seconds(rounded_mean(votes)),"within-five-seconds"
    best=cluster(votes,5000)
    if len(best)*2>len(votes):return seconds(rounded_mean(best)),"majority-within-five-seconds"
    return 0,"no-duration-majority"
def date_vote(candidates):
    vals=sorted({d for v in candidates if (d:=day(v))})
    if not vals:return None,"no-date-evidence"
    if (vals[-1]-vals[0]).days<=5:return vals[0],"earliest-within-five-days" if len(vals)>1 else "single-release-day"
    return None,"date-spread-over-five-days"
def inside_month(r,d):
    if not d:return False
    if r.get("dateKind")!="archive-month":return True
    start,end=epoch_day(r.get("date")),epoch_day(r.get("dateEnd"))
    return not(start and end) or start<=d<=end
ARCHIVE_GRACE_DAYS=30

def archive_date_vote(r,candidates):
    """Apply the archive boundary rule only to missing days.
    A source day is never passed here. Keep all raw dates in the audit.
    Dates more than 30 days beyond a boundary require review.
    """
    start,end=epoch_day(r.get("date")),epoch_day(r.get("dateEnd"))
    if r.get("dateKind")!="archive-month" or not start or not end or end<start:
        picked,reason=date_vote(candidates)
        return picked,reason,{}
    values=sorted({d for v in candidates if (d:=day(v))})
    info={"archiveMonth":r.get("archiveMonthLabel",""),"archiveStart":start.isoformat(),
          "archiveEnd":end.isoformat(),"dateCandidates":[]}
    adjusted=[]
    for value in values:
        gap=max((start-value).days,(value-end).days,0)
        item={"date":value.isoformat(),"outsideDays":gap,
              "direction":"before" if value<start else "after" if value>end else "inside"}
        if gap<=ARCHIVE_GRACE_DAYS:
            selected=max(start,min(end,value))
            item["adjustedDay"]=selected.isoformat()
            adjusted.append(selected)
        info["dateCandidates"].append(item)
    if any(x["outsideDays"]>ARCHIVE_GRACE_DAYS for x in info["dateCandidates"]):
        return None,"outside-archive-over-30-days",info
    picked,reason=date_vote([d.isoformat() for d in adjusted])
    if picked:
        if picked==start and any(x["direction"]=="before" and x.get("adjustedDay")==picked.isoformat() for x in info["dateCandidates"]):
            reason="archive-first-day"
        elif picked==end and any(x["direction"]=="after" and x.get("adjustedDay")==picked.isoformat() for x in info["dateCandidates"]):
            reason="archive-last-day"
    return picked,reason,info

def provider(url):
    from urllib.parse import urlparse
    h=(urlparse(url).hostname or "").lower()
    if h.endswith("apple.com"):return "itunes"
    if h.startswith("music.amazon."):return "amazon-music"
    if h.endswith("24six.app"):return "24six"
    if h.endswith("musicbrainz.org"):return "musicbrainz"
    if h.endswith("nigun.pages.dev"):return "nigun"
    if h.endswith("archive.org"):return "news"
    return h.removeprefix("www.")
def permitted_evidence(x):
    from urllib.parse import urlsplit
    host=(urlsplit(x.get("url","")).hostname or "").lower().rstrip(".")
    label=re.sub(r"[^a-z0-9]","",str(x.get("provider","")).casefold())
    return not ("kolhalashon" in label or "kolhalashon" in host or "קול הלשון" in str(x.get("provider","")))

def candidates(cross_rows,official_rows):
    d=collections.defaultdict(list);dates=collections.defaultdict(list)
    for r in cross_rows:
        k=key(r)
        for x in r.get("durationCandidates",[]):
            d[k].append((x["source"],x["value"]))
        for x in r.get("publicationCandidates",[]):dates[k].append(x["value"])
    for r in official_rows:
        k=key(r)
        for x in r.get("matches",[]):
            if not permitted_evidence(x):continue
            if x.get("audioDurationMs"):d[k].append((x["provider"],x["audioDurationMs"]))
            for field in ("audioFirstReleaseDay","audioEditionReleaseDay"):
                if x.get(field):dates[k].append(x[field])
    return d,dates
def unassigned_bot(row):
    return (row.get("source")=="bot" and str(row.get("id","")).startswith("s:")
            and not row.get("archiveMonthId") and not row.get("archiveMonthLabel"))

def measured_replacement(row,obs):
    """Only replace an explicitly inferred duration for the same revision."""
    old=(row.get("fileEvidence") or {}).get("durationMs")
    new=(obs.get("fieldEvidence") or {}).get("durationMs")
    if not (key(row)==key(obs) and isinstance(old,list) and len(old)==3
            and old[0]==row.get("durationMs") and old[1] in {
                "external-audio-exact-majority","external-audio-within-five-seconds",
                "external-audio-majority-within-five-seconds"}
            and isinstance(new,list) and len(new)==3 and new[0]==obs.get("durationMs")
            and seconds(new[0]) and new[1] in {"full-decoded-audio","whole-audio-packets","verified-audio-header"}
            and type(new[2]) is int and new[2]>0):
        return False
    return all(not row.get(f) or not obs.get(f) or row[f]==obs[f] for f in ("size","md5","driveId"))

def resolve(doc,inv,cross_rows,official_rows,archive,date_only=False,overrides=None):
    overrides=overrides or {}
    ds,dates=candidates(cross_rows,official_rows)
    catalog_days={key(record):{x["value"] for x in record.get("publicationCandidates",[])} for record in cross_rows}
    announcements=collections.defaultdict(set)
    for record in official_rows:
        for item in record.get("matches",[]):
            if (item.get("kind")=="publication-announcement" and permitted_evidence(item)
                    and item.get("provider")== "inn" and item.get("url","").startswith("https://www.inn.co.il/news/")):
                announcements[key(record)].add(item.get("audioFirstReleaseDay"))
    obs={key(r):r for r in inv["observations"]}
    # A bulk Drive copy can span midnight. Keep historical modification
    # observations in the detection set even after the song gets a better date.
    batches=collections.defaultdict(set)
    for item in list(obs.values())+doc["items"]:
        if item.get("source")!="bot":continue
        when=epoch_day(item.get("verifiedDriveModified"))
        if not when and item.get("dateKind") in ("drive-modified","drive-modified-day"):
            when=epoch_day(item.get("date"))
        if when:batches[when].add(item["id"])
    blocked={day for day,ids in batches.items() if len(ids)>=100}
    blocked.update((dt.date(2025,5,8),dt.date(2025,5,9)))
    stats=collections.defaultdict(collections.Counter); changes=[]; pending=[]
    for r in doc["items"]:
        k=key(r);o=obs.get(k,{});c=stats[r["source"]];c["rows"]+=1
        dur=seconds(o.get("durationMs")) or seconds(r.get("durationMs"))
        a=archive(r)
        own=exact(r)
        upload=next((x for x in [exact(o) if o.get("dateKind") in ("drive-created","source-upload") else None,epoch_day(r.get("driveUploadDate")),epoch_day(o.get("driveUploadDate"))] if x),None)
        c["beforeMissingDuration"]+=not a and not dur
        c["beforeMissingExactDate"]+=not own
        decision={"source":k[0],"id":k[1],"url":k[2],"revision":k[3],"title":r.get("title","")}
        proof=o.get("fieldEvidence",{}).get("durationMs")
        if not date_only and not a and measured_replacement(r,o):
            decision.update(previousDurationMs=r["durationMs"],previousProof=r["fileEvidence"]["durationMs"],
                            durationMs=proof[0],durationRule=proof[1])
            r["durationMs"]=proof[0]
            r["fileEvidence"]["durationMs"]=proof
            c["verifiedInferenceReplacements"]+=1
        if (not date_only and not a and not r.get("durationMs") and dur
                and isinstance(proof,list) and len(proof)==3 and proof[0]==o.get("durationMs")
                and proof[1] in {"public-drive-viewer","full-decoded-audio","whole-audio-packets","verified-audio-header"}
                and type(proof[2]) is int and proof[2]>0
                and not (r.get("size") and o.get("size") and r["size"]!=o["size"])):
            r["durationMs"]=proof[0]
            r.setdefault("fileEvidence",{})["durationMs"]=proof
            decision.update(durationMs=proof[0],durationRule=proof[1])
            c["newDuration"]+=1
            c["directDurationPromoted"]+=1
        if not a and not dur:
            val,reason=audio_vote(ds[k]) if not date_only else (0,"date-only-pass")
            if val:
                r["durationMs"]=val*1000
                r.setdefault("fileEvidence",{})["durationMs"]=[val*1000,"external-audio-"+reason,int(time.time()*1000)]
                decision.update(durationMs=val*1000,durationRule=reason)
                c["newDuration"]+=1;c["duration_"+reason]+=1
            else:
                c["remainingDuration"]+=1
                c["durationPending_"+("no-evidence" if not ds[k] else reason)]+=1
                decision["durationPending"]="no-evidence" if not ds[k] else reason
        elif a:c["durationNotApplicable"]+=1
        # A day supplied by the original catalog always wins. Otherwise use
        # public Drive upload, then outside publication/release evidence.
        fallback=r.get("dateKind") in ("drive-modified","drive-modified-day")
        if own and fallback:
            c["modificationFallback"]+=1
        if unassigned_bot(r):
            c["dateExcludedNoArchiveMonth"]+=1
        elif not own or (fallback and upload and upload<=dt.date.today()):
            modified=epoch_day(o.get("verifiedDriveModified")) if r.get("source")=="bot" and not upload else None
            if modified and (modified in blocked or dates[k] or overrides.get(k)):
                if modified in blocked:c["bulkModificationRejected"]+=1
                modified=None
            if modified and modified<=dt.date.today():
                upload=modified
            vals=[upload.isoformat()] if upload else dates[k]
            picked,reason,detail=archive_date_vote(r,vals)
            if (not picked and not upload and reason=="date-spread-over-five-days"
                    and r.get("dateKind")=="unknown" and announcements.get(k)):
                first=min(day(v) for v in vals if day(v))
                if first.isoformat() in announcements[k] and first.isoformat() in catalog_days.get(k,set()):
                    picked,reason=first,"earliest-announced-and-corroborated"
            # Explicit user adjudication is bound to this exact file identity.
            # It may deliberately lie outside the archive month. A usable
            # original source or Drive day still takes priority.
            approved=overrides.get(k)
            if approved and not (upload and picked):
                picked,reason=approved,"user-approved"
            if picked:
                direct=upload and picked==upload and reason not in ("archive-first-day","archive-last-day","user-approved")
                r.update(date=stamp(picked),dateEnd=0,dateKind="drive-modified" if direct and modified else "drive-created" if direct else "user-approved" if reason=="user-approved" else "external-release")
                decision.update(date=picked.isoformat(),dateRule="source-drive-modification" if direct and modified else "source-drive-upload" if direct else reason)
                if detail and reason in ("archive-first-day","archive-last-day","user-approved"):decision.update(detail)
                if direct and modified:c["newDate"]+=1;c["date_drive-modified"]+=1
                elif direct:c["directUploadPromoted"]+=1
                else:c["newDate"]+=1;c["date_"+reason]+=1
            else:
                c["remainingExactDate"]+=1
                c["datePending_"+reason]+=1
                decision["datePending"]=reason
                if detail and vals:decision.update(detail)
                elif vals:decision["dateCandidates"]=sorted(set(vals))
        # Only one canonical date in the exported catalog. Keep alternative
        # evidence in scan reports, not in the app's serialized record.
        for field in ("driveUploadDate","driveUploadDatePrecision","driveUploadDateNeedsReview","audioReleaseDay","youtubeUploadDay","youtubePublishedDay","publicationDay"):
            r.pop(field,None)
        if "durationMs" in decision or "date" in decision:changes.append(decision)
        if "durationPending" in decision or "datePending" in decision:pending.append(decision)
    return stats,changes,pending
class Tests(unittest.TestCase):
    def test_excluded_provider(self):
        r=dict(source="bot",id="x",url="https://example.invalid/a",matches=[{"provider":"kolhalashon","audioDurationMs":3755000,"audioFirstReleaseDay":"2025-09-02"},{"provider":"other","url":"https://www.kolhalashon.com/a","audioDurationMs":3755000},{"provider":"itunes","url":"https://music.apple.com/a","audioDurationMs":120000}])
        ds,dates=candidates([], [r])
        self.assertEqual(ds[key(r)],[("itunes",120000)])
        self.assertFalse(dates[key(r)])
        self.assertFalse(permitted_evidence({"provider":"קול הלשון"}))
        self.assertFalse(permitted_evidence({"provider":"Kol-Halashon"}))
    def test_replace_only_inferred_duration(self):
        r=dict(source="news",id="x",url="https://test.invalid/file",durationMs=67100,size=101,
               fileEvidence={"durationMs":[67100,"external-audio-within-five-seconds",100]})
        o=dict(source="news",id="x",url=r["url"],durationMs=62000,size=101,
               fieldEvidence={"durationMs":[62000,"full-decoded-audio",200]})
        for field,value in [("size",99),("revision","next"),("url","other"),("durationMs",62001)]:
            self.assertFalse(measured_replacement(r,{**o,field:value}))
        _,changes,_=resolve({"items":[r]},{"observations":[o]},[],[],lambda _:False)
        self.assertEqual(r["durationMs"],62000)
        self.assertEqual(changes[0]["previousDurationMs"],67100)
        self.assertFalse(measured_replacement(r,o))
    def test_clock(self):
        self.assertEqual(clock("03:48:220"),228)
        self.assertEqual(clock("03:48.220"),228)
        self.assertEqual(clock("1:02:03"),3723)
        self.assertEqual(seconds(228220),228)
    def test_reject_wide_midpoint(self):self.assertEqual(audio_vote([("a",60000),("b",70000)])[0],0)
    def test_independent_audio(self):
        self.assertEqual(audio_vote([("a",60000),("a",61000)])[0],0)
        self.assertEqual(audio_vote([("a",60000),("b",60000),("c",65000)])[0],60)
    def test_arrival_is_exact(self):
        day=dt.date(2026,12,12)
        self.assertEqual(exact(dict(date=stamp(day),dateKind="archive-arrival")),day)
    def test_tolerance(self):self.assertEqual(audio_vote([("a",60000),("b",65000)])[0],63)
    def test_raw_millisecond_boundary(self):
        self.assertEqual(audio_vote([("a",60000),("b",65001)])[0],0)
        self.assertEqual(audio_vote([("a",60000),("b",65000),("c",70000)])[0],0)
        self.assertEqual(audio_vote([("a",60000),("a",65001),("b",62000)])[0],0)
        self.assertEqual(audio_vote([("",60000),("b",60000)])[0],0)
    def test_majority(self):self.assertEqual(audio_vote([("news",228220),("nigun",226373),("shmil",62000)])[0],227)
    def test_outlier(self):self.assertEqual(audio_vote([("a",228000),("b",18000000)])[0],0)
    def test_distinct_sources(self):self.assertEqual(audio_vote([("a",60000),("a",60000),("b",70000),("c",71000)])[0],71)
    def test_no_majority(self):self.assertEqual(audio_vote([("a",60000),("b",70000),("c",80000)])[0],0)
    def test_earliest(self):
        self.assertEqual(date_vote(["2025-01-06","2025-01-01"])[0],dt.date(2025,1,1))
        self.assertIsNone(date_vote(["2025-01-07","2025-01-01"])[0])
    def test_archive_boundaries(self):
        r=dict(dateKind="archive-month",date=stamp(dt.date(2025,10,12)),dateEnd=stamp(dt.date(2025,11,10)))
        for candidate,wanted,rule in [
            ("2025-09-12","2025-10-12","archive-first-day"),
            ("2025-12-10","2025-11-10","archive-last-day"),
            ("2025-10-22","2025-10-22","single-release-day"),
            ("2025-09-11",None,"outside-archive-over-30-days"),
            ("2025-12-11",None,"outside-archive-over-30-days")]:
            d,why,_=archive_date_vote(r,[candidate])
            self.assertEqual(d.isoformat() if d else None,wanted);self.assertEqual(why,rule)
        d,why,_=archive_date_vote(r,["2025-09-15","2025-10-11"])
        self.assertEqual(d,dt.date(2025,10,12));self.assertEqual(why,"archive-first-day")
        d,why,_=archive_date_vote(r,["2025-10-15","2025-10-25"])
        self.assertIsNone(d);self.assertEqual(why,"date-spread-over-five-days")
        d,why,_=archive_date_vote(r,["2025-09-11","2025-10-15"])
        self.assertIsNone(d);self.assertEqual(why,"outside-archive-over-30-days")
    def test_zip_from_exact_source(self):
        r=dict(source="news",id="x",url="https://example.invalid/a",title="Album",mime="audio/mpeg",sizeEstimate=56*1024*1024)
        c={**r,"mime":"application/zip","expectedSizeEstimate":r["sizeEstimate"],"evidence":{"url":"https://example.invalid/post"}}
        self.assertEqual(len(apply_source_formats([r],{"observations":[]},[c])),1)
        self.assertEqual(r["mime"],"application/zip")
        r["mime"]="audio/mpeg";r["durationMs"]=1000
        self.assertFalse(apply_source_formats([r],{"observations":[]},[c]))
        self.assertEqual(r["mime"],"audio/mpeg")
    def test_user_adjudication(self):
        r=dict(source="bot",id="x",url="https://example.invalid/a.mp3",date=stamp(dt.date(2025,1,1)),dateEnd=stamp(dt.date(2025,1,30)),dateKind="archive-month")
        chosen=dt.date(2025,6,2)
        doc={"items":[r]}
        stats,changes,pending=resolve(doc,{"observations":[]},[],[],lambda x:False,date_only=True,overrides={key(r):chosen})
        self.assertEqual(exact(r),chosen)
        self.assertEqual(r["dateKind"],"user-approved")
        self.assertEqual(r["dateEnd"],0)
        self.assertEqual(stats["bot"]["date_user-approved"],1)
        self.assertEqual(changes[0]["dateRule"],"user-approved")
        r.update(date=stamp(dt.date(2025,1,5)),dateEnd=0,dateKind="publication")
        stats,changes,pending=resolve(doc,{"observations":[]},[],[],lambda x:False,date_only=True,overrides={key(r):chosen})
        self.assertEqual(exact(r),dt.date(2025,1,5))
        self.assertFalse(changes)
    def test_measured_duration_promoted_only_with_matching_proof(self):
        for size,proof,expected in [(100,60500,60500),(101,60500,0),(100,60000,0)]:
            row=dict(source="bot",id="x",url="https://example.invalid/a",size=100)
            obs=dict(row,size=size,durationMs=60500,fieldEvidence={"durationMs":[proof,"public-drive-viewer",100]})
            resolve({"items":[row]},{"observations":[obs]},[],[],lambda x:False)
            self.assertEqual(row.get("durationMs",0),expected)
    def test_unassigned_bot_stays_undated(self):
        row=dict(source="bot",id="s:500",url="https://example.invalid/a",date=0,dateKind="unknown")
        obs=dict(row,verifiedDriveModified=1600000000000)
        stats,_changes,_pending=resolve({"items":[row]},{"observations":[obs]},[],[],lambda x:False)
        self.assertEqual(stats["bot"]["dateExcludedNoArchiveMonth"],1)
        self.assertEqual(row["date"],0)

    def test_first_publication_needs_catalog_confirmation(self):
        for first,ok in [("2020-09-29",True),("2020-09-28",False)]:
            row=dict(source="bot",id="x",url="https://example.invalid/a",dateKind="unknown")
            cross=[dict(row,publicationCandidates=[{"value":"2020-09-29"},{"value":"2020-10-13"}])]
            info=[dict(row,matches=[dict(kind="publication-announcement",provider="inn",
                 url="https://www.inn.co.il/news/452115",audioFirstReleaseDay=first)])]
            resolve({"items":[row]},{"observations":[]},cross,info,lambda x:False)
            self.assertEqual(bool(exact(row)),ok)
    def test_bulk_change_is_not_release(self):
        for n,date in ((100,dt.date(2025,6,1)),(1,dt.date(2025,5,9))):
            rows=[dict(source="bot",id=str(i),url="https://example.invalid/"+str(i),dateKind="unknown") for i in range(n)]
            obs=[dict(row,verifiedDriveModified=stamp(date)) for row in rows]
            resolve({"items":rows},{"observations":obs},[],[],lambda x:False)
            self.assertTrue(all(not exact(row) for row in rows))
    def test_modified_fallback(self):
        for created,expected in [(None,"drive-modified"),(dt.date(2024,2,1),"drive-created")]:
            row=dict(source="bot",id="x",url="https://example.invalid/a",dateKind="unknown")
            obs=dict(row,verifiedDriveModified=stamp(dt.date(2024,2,2)))
            if created:obs["driveUploadDate"]=stamp(created)
            resolve({"items":[row]},{"observations":[obs]},[],[],lambda x:False)
            self.assertEqual(row["dateKind"],expected)
            self.assertEqual(exact(row),created or dt.date(2024,2,2))
    def test_late_upload(self):
        for kind in ("drive-modified","drive-modified-day"):
            row=dict(source="bot",id="x",url="https://example.invalid/a",dateKind=kind,date=stamp(dt.date(2024,2,2)))
            obs=dict(row,driveUploadDate=stamp(dt.date(2024,2,1)))
            resolve({"items":[row]},{"observations":[obs]},[],[],lambda x:False)
            self.assertEqual(row["dateKind"],"drive-created")
            self.assertEqual(exact(row),dt.date(2024,2,1))
    def test_priorities(self):
        r=dict(source="bot",id="x",url="https://example.invalid/a.mp3",date=stamp(dt.date(2025,1,1)),dateKind="publication",durationMs=60000,driveUploadDate=stamp(dt.date(2025,1,2)))
        doc={"items":[r]};cross=[{**r,"durationCandidates":[{"source":"news","value":90000}],"publicationCandidates":[{"value":"2025-01-04"}]}]
        stats,changes,pending=resolve(doc,{"observations":[]},cross,[],lambda x:False)
        self.assertFalse(changes);self.assertEqual(r["durationMs"],60000);self.assertEqual(exact(r),dt.date(2025,1,1));self.assertNotIn("driveUploadDate",r)
def apply_source_formats(rows,inventory,corrections):
    observations={key(r):r for r in inventory["observations"]}
    by_key={key(r):r for r in rows}
    changes=[]
    for c in corrections:
        k=key(c); row=by_key.get(k)
        if row is None:continue
        if c["mime"]!="application/zip" or not c.get("evidence",{}).get("url"):raise ValueError("Unsupported source-format correction")
        if row.get("mime")==c["mime"]:continue
        if (row.get("title")!=c["title"] or row.get("sizeEstimate")!=c["expectedSizeEstimate"]
                or row.get("durationMs") or observations.get(k,{}).get("durationMs")):
            continue # changed source record or contrary measurement: do not guess
        row["mime"]=c["mime"]
        changes.append({"source":k[0],"id":k[1],"url":k[2],"revision":k[3],"mime":c["mime"],"evidence":c["evidence"]})
    return changes

def main():
    ap=argparse.ArgumentParser()
    ap.add_argument("--catalog",type=pathlib.Path,required=True)
    ap.add_argument("--inventory",type=pathlib.Path,required=True)
    ap.add_argument("--output",type=pathlib.Path,required=True)
    ap.add_argument("--audit",type=pathlib.Path,required=True)
    ap.add_argument("--dates-only",action="store_true",help="Reconcile date fields without importing new durations")
    ap.add_argument("--original-source-baseline",type=pathlib.Path,help="Recognize prior inferred durations so they cannot become independent votes")
    a=ap.parse_args()
    cross=runpy.run_path(str(pathlib.Path(__file__).with_name("cross-catalog-metadata.py")))
    original=read(a.catalog); inv=read(a.inventory)
    before={key(r):dict(r,fileEvidence=dict(r.get("fileEvidence") or {})) for r in original["items"]}
    if len(before)!=len(original["items"]):raise ValueError("duplicate identity")
    # The initial approved resolution added duration values without provenance.
    # Mark those existing values, not new measurements, by exact identity.
    marked=0
    if a.original_source_baseline:
        baseline={key(r):r for r in read(a.original_source_baseline)["items"]}
        for row in original["items"]:
            old=baseline.get(key(row))
            if old is not None and not old.get("durationMs") and row.get("durationMs"):
                ev=row.setdefault("fileEvidence",{})
                if not ev.get("durationMs"):
                    ev["durationMs"]=[row["durationMs"],"external-audio-prior-canonical",int(time.time()*1000)]
                    marked+=1
    formats=pathlib.Path("reports/verified-source-format-corrections.json")
    format_changes=apply_source_formats(original["items"],inv,read(formats)["records"] if formats.is_file() else [])
    cross_rows,_=cross["collect"](original["items"],inv)
    official=[r for p in pathlib.Path("reports/official-audio-metadata").glob("matches-*.json") for r in read(p)]
    references={(r["source"],r["id"],hashlib.sha256(r["url"].encode()).hexdigest()):r["url"] for r in original["items"]}
    for p in sorted(pathlib.Path("reports/verified-web-audio").glob("evidence-*.json")):
        for record in read(p)["records"]:
            if "catalogUrlSha256" in record:
                url=references.get((record["source"],record["id"],record["catalogUrlSha256"]))
                if not url:continue
                record["url"]=url
            if record.get("verifiedBy")!="web-source-excerpt":raise ValueError("Unreviewed external evidence")
            for match in record["matches"]:
                if not match.get("url","").startswith("https://"):raise ValueError("Missing evidence link")
                if match.get("audioDurationMs") and match.get("kind") not in ("published-audio-track","published-audio-recording"):raise ValueError("Video duration is not audio evidence")
            official.append(record)
    override_file=pathlib.Path("reports/user-approved-canonical-dates.json")
    overrides={}
    if override_file.is_file():
        for item in read(override_file)["records"]:
            k=key(item)
            d=day(item["date"])
            if item.get("approvedBy")!="user" or not d or k in overrides:
                raise ValueError("Invalid user-approved date")
            overrides[k]=d
    stats,changes,pending=resolve(original,inv,cross_rows,official,cross["archive"],date_only=a.dates_only,overrides=overrides)
    for k,approved in overrides.items():
        if k in before and not unassigned_bot(before[k]) and not exact(before[k]):
            current=next(r for r in original["items"] if key(r)==k)
            if current.get("dateKind")!="drive-created" and exact(current)!=approved:
                raise ValueError("Explicit user date did not apply: "+str(k[:2]))
    after={key(r):r for r in original["items"]}
    assert before.keys()==after.keys()
    verified={key(r):r for r in inv["observations"]}
    replaced=0
    for k,b in before.items():
        r=after[k]
        assert r.get("size")==b.get("size"),"size changed"
        if b.get("durationMs") and b["durationMs"]!=r["durationMs"]:
            assert measured_replacement(b,verified[k]) and r["durationMs"]==verified[k]["durationMs"]
            replaced+=1
        if exact(b):assert exact(b)==exact(r),"existing day overwritten"
    raw=gzip.compress(json.dumps(original,ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0)
    a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_bytes(raw)
    summary={"status":"resolved-canonical-catalog","catalogInputSha256":hashlib.sha256(a.catalog.read_bytes()).hexdigest(),"inventorySha256":hashlib.sha256(a.inventory.read_bytes()).hexdigest(),"snapshotSha256":hashlib.sha256(raw).hexdigest(),"rows":len(after),"counts":stats,"changedRows":len(changes),"pendingRows":len(pending),"source":"cross-catalog plus official audio search and reviewed web audio evidence; unreviewed notes excluded","existingExactDatesOverwritten":0,"existingDurationsOverwritten":replaced}
    summary["sourceFormatCorrections"]=len(format_changes)
    dump(a.audit/"source-format-corrections.json",format_changes)
    summary["priorDurationProvenanceAdded"]=marked
    summary["archiveGraceDays"]=ARCHIVE_GRACE_DAYS
    summary["datesOnly"]=a.dates_only
    dump(a.audit/"summary.json",summary);dump(a.audit/"decisions.json",changes);dump(a.audit/"pending.json",pending)
    dump(a.audit/"archive-boundary-review.json",[r for r in pending if r.get("datePending")=="outside-archive-over-30-days"])
    dump(a.audit/"external-date-conflicts.json",[r for r in pending if r.get("datePending")=="date-spread-over-five-days"])
    print(json.dumps(summary,ensure_ascii=False,indent=2))
if __name__=="__main__":
    import sys
    if "--self-test" in sys.argv:unittest.main(argv=[sys.argv[0]])
    else:main()
