#!/usr/bin/env python3
"""Audit all catalogued ShirBot identities; optionally collect official metadata.

No media downloads. One canonical creation timestamp in the staging record.
Never use a positional viewer field as a timestamp or a playback duration.
Do not replace existing catalog measurements until the evidence is integrated.
"""
import argparse
import collections
import email.utils
import gzip
import json
import os
import pathlib
import runpy
import time
import unittest

import requests

P=runpy.run_path("scripts/drive-metadata-pilot.py")
REC=P["REC"]
ROOT=P["ROOT"]
OUT=ROOT/"drive-metadata-rescan.json.gz"
REPORT=pathlib.Path("drive-metadata-rescan-report.json")
SOURCE_ORDER=("news","nigun","shmil","bot")
METADATA_SCOPE="https://www.googleapis.com/auth/drive.metadata.readonly"

def authenticated_session(api_key,oauth_json):
    """Use explicit user-authorized or service-account metadata access when available."""
    if oauth_json:
        import google.auth
        from google.auth.transport.requests import AuthorizedSession
        info=json.loads(oauth_json)
        if not isinstance(info,dict) or info.get("type") not in ("authorized_user","service_account"):
            raise ValueError("Unsupported credential type")
        # Credentials are supplied solely as a repository secret; never logged or persisted.
        # Use a metadata-only OAuth scope and no delegated impersonation.
        credentials,_=google.auth.load_credentials_from_dict(info,scopes=[METADATA_SCOPE])
        return AuthorizedSession(credentials), "oauth_metadata_readonly"
    if api_key:
        client=requests.Session()
        client.headers["X-Goog-Api-Key"]=api_key
        return client,"public_api_key"
    return None,"not_configured"

def catalog_entries(snapshot, inventory):
    observations={REC["key"](r):r for r in inventory["observations"]}
    attempts={REC["key"](r):r for r in inventory.get("attempts",[])}
    result={}
    for row in snapshot["items"]:
        if row.get("source") not in SOURCE_ORDER:continue
        k=REC["key"](row)
        ident=P["identity"](row)
        # Nigun publishes the Google file id in /d/<id>/<filename>.
        # Keep the catalog key unchanged; never infer ids from /dl/ post links.
        if not ident and row["source"]=="nigun" and row.get("driveId"):
            fid=row["driveId"]
            if row["url"].startswith("https://nigun.pages.dev/d/"+fid+"/"):
                ident=P["identity"]({**row,"url":"https://drive.google.com/file/d/"+fid+"/view"})
        if not ident:
            resolved=attempts.get(k,{}).get("driveMetadataUrl")
            if resolved:ident=P["identity"]({**row,"url":resolved})
        if not ident:continue
        if k in result:continue
        result[k]=(row,ident,observations.get(k,{}))
    return result

def build_report(entries, records):
    result=collections.defaultdict(collections.Counter)
    for k,(row,ident,old) in entries.items():
        c=result[row["source"]]
        c["drive_files"]+=1
        c["existing_size"]+=bool(old.get("size"))
        c["existing_duration"]+=bool(old.get("durationMs"))
        c["existing_dated_rows"]+=bool(row.get("date"))
        c["existing_date_kind_"+str(row.get("dateKind") or "unknown")]+=1
        meta=records.get(k,{})
        c["attempted_official_metadata"]+=bool(meta.get("checkedAt"))
        c["checked_official_metadata"]+=bool(meta.get("metadataVerified"))
        c["verified_drive_created_date"]+=bool(meta.get("metadataVerified") and meta.get("date"))
        c["verified_drive_size"]+=bool(meta.get("metadataVerified") and meta.get("size"))
        c["provider_duration_candidates"]+=bool(meta.get("providerDurationMs"))
        c["size_after"]+=bool(old.get("size") or meta.get("size"))
        c["duration_after"]+=bool(old.get("durationMs"))
    return {s:dict(result[s]) for s in SOURCE_ORDER if s in result}

def source_priority(entries,snapshot=None,inventory=None):
    # Whole-catalog Bot audit includes rows whose audio fields were complete.
    # Earlier instruction: finish the three smaller sources first.
    small={row["source"] for row,_,old in entries.values()
           if row["source"]!="bot" and not (old.get("size") and old.get("durationMs"))}
    if snapshot is not None and inventory is not None:
        known={REC["key"](r):r for r in inventory["observations"]}
        small.update(r["source"] for r in snapshot["items"] if r.get("source") in SOURCE_ORDER[:-1]
                     and not (known.get(REC["key"](r),{}).get("size") and known.get(REC["key"](r),{}).get("durationMs")))
    return small or {"bot"}

def load_records(entries):
    if not OUT.exists():return {}
    value=REC["load_gzip"](OUT.read_bytes())
    return {REC["key"](r):r for r in value.get("records",[]) if REC["key"](r) in entries}

def save(records, report):
    tmp=OUT.with_suffix(".incoming")
    tmp.write_bytes(gzip.compress(json.dumps({"version":1,"records":list(records.values())},
                  ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0))
    tmp.replace(OUT)
    REPORT.write_text(json.dumps(report,indent=2,sort_keys=True)+"\n",encoding="utf-8")

def record_response(k,ident,old,previous,val,checked):
    """Never combine data from different content revisions or unverified identities."""
    base=dict(zip(("source","id","url","revision"),k),checkedAt=checked,
              driveFileId=ident[0],resourceKey=ident[1],method="drive-api-metadata")
    if not val:
        return {**previous,**base,"retryAt":checked+7*86400000}
    old_md5=old.get("md5","")
    if ((val.get("size") and old.get("size") and val["size"]!=old["size"])
            or (val.get("md5") and old_md5 and val["md5"].lower()!=old_md5.lower())):
        return dict(base,metadataVerified=False,contentConflict=True,retryAt=checked+7*86400000)
    # A duration candidate is not a verified audio duration. Preserve it only
    # as diagnostic evidence until the file-details field is independently validated.
    result={**previous,**base,**val,"metadataVerified":True,"contentConflict":False}
    if not (result.get("date") and result.get("size") and old.get("durationMs")):
        result["retryAt"]=checked+7*86400000
    else:result["retryAt"]=0
    return result

def retry_deadline(header,now,minimum_seconds):
    try:return now+max(minimum_seconds,int(header or 0))*1000
    except ValueError:
        try:return max(now+minimum_seconds*1000,int(email.utils.parsedate_to_datetime(header).timestamp()*1000))
        except (ValueError,TypeError,OverflowError):return now+minimum_seconds*1000

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--limit",type=int,default=500)
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["drive-metadata-rescan"]);return
    snapshot=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))
    inventory=REC["load_gzip"]((ROOT/REC["NAME"]).read_bytes())
    entries=catalog_entries(snapshot,inventory)
    records=load_records(entries)
    active=source_priority(entries,snapshot,inventory)
    api_key=os.environ.get("DRIVE_METADATA_API_KEY","")
    oauth_json=os.environ.get("DRIVE_METADATA_OAUTH_JSON","")
    report={"scope":"All catalogued Drive identities, including previously complete Bot audio fields",
            "active_sources":sorted(active),"api_configured":bool(api_key or oauth_json),
            "auth_mode":"oauth_metadata_readonly" if oauth_json else "public_api_key" if api_key else "not_configured",
            "requests":0,"status":"audit_only","errors":{}}
    # Existing verified metadata is never erased. A bounded resume is used
    # only with an explicit official API credential, no media or internal API.
    client=None
    if api_key or oauth_json:
        try:
            client,mode=authenticated_session(api_key,oauth_json)
            report["auth_mode"]=mode
        except Exception:
            # Authentication exceptions may include sensitive credential details.
            # Do not echo them, even in the CI log.
            report["status"]="blocked_invalid_metadata_credential"
    if client is not None:
        report["status"]="scanning"
        errors=collections.Counter()
        client.headers.update({"User-Agent":"MusicUpdater-CatalogMetadata/1.0","Accept-Encoding":"identity"})
        queue=sorted(((k,v) for k,v in entries.items() if v[0]["source"] in active and
                (v[0]["source"]=="bot" or not(v[2].get("size") and v[2].get("durationMs"))) and
                not (records.get(k,{}).get("metadataVerified") and records.get(k,{}).get("date") and records.get(k,{}).get("size") and v[2].get("durationMs"))),
                key=lambda x:(SOURCE_ORDER.index(x[1][0]["source"]),bool(x[1][2].get("size")),x[0]))
        now=int(time.time()*1000)
        # Honor the existing Drive provider cooldown, even for a new route.
        prior_report=json.loads(pathlib.Path("fresh-scan-report.json").read_text())
        deadline=int(prior_report.get("retry_at_ms",{}).get("drive",0))
        old_report=json.loads(REPORT.read_text()) if REPORT.exists() else {}
        deadline=max(deadline,int(old_report.get("retry_at_ms",0)))
        if now<deadline:report.update(status="provider_cooldown",retry_at_ms=deadline)
        else:
            for k,(row,(fid,resource_key),old) in queue:
                if report["requests"]>=max(1,min(1000,a.limit)):break
                if now<int(records.get(k,{}).get("retryAt",0)):continue
                headers={"X-Goog-Drive-Resource-Keys":fid+"/"+resource_key} if resource_key else {}
                report["requests"]+=1
                try:
                    with client.get("https://www.googleapis.com/drive/v3/files/"+fid,
                            params={"fields":P["FIELDS"],"supportsAllDrives":"true"},headers=headers,stream=True,allow_redirects=False,timeout=(10,15)) as r:
                        code=r.status_code
                        if code in (401,403,429) or code>=500 or r.headers.get("Retry-After"):
                            errors[str(code)]+=1
                            report.update(status="provider_or_credential_blocked",retry_at_ms=retry_deadline(r.headers.get("Retry-After"),int(time.time()*1000),24*3600))
                            break
                        val={}
                        if code==200 and r.headers.get("Content-Type","").lower().startswith("application/json"):
                            raw=r.raw.read(P["LIMIT"]+1,decode_content=True)
                            if len(raw)<=P["LIMIT"]:val=P["named"](json.loads(raw),fid)
                        if not val:errors[str(code) if code!=200 else "identity_or_fields_missing"]+=1
                        record=record_response(k,(fid,resource_key),old,records.get(k,{}),val,int(time.time()*1000))
                        if record.get("contentConflict"):errors["content_conflict"]+=1
                        records[k]=record
                except (requests.RequestException,ValueError,OSError):
                    errors["request_or_parse_error"]+=1
                    report.update(status="request_failed",retry_at_ms=int(time.time()*1000)+3600000)
                    break
                time.sleep(1.5)
            else:
                if report["status"]=="scanning":report["status"]="pass_finished"
            if report["status"]=="scanning":report["status"]="batch_finished"
        report["errors"]=dict(errors)
    elif report["status"]!="blocked_invalid_metadata_credential":
        report["status"]="blocked_missing_official_api_credential"
    report["by_source"]=build_report(entries,records)
    report["bot_rescan_target"]=sum(1 for row,_,_ in entries.values() if row["source"]=="bot")
    save(records,report)
    print(json.dumps(report,sort_keys=True))

class Tests(unittest.TestCase):
    def test_nigun_provider_id_requires_exact_published_path(self):
        row={"source":"nigun","id":"n:1","url":"https://nigun.pages.dev/d/abcdefghijk/file.mp3","driveId":"abcdefghijk"}
        inventory={"observations":[]}
        def lookup(r):return catalog_entries({"items":[r]},inventory)
        self.assertEqual(lookup(row)[REC["key"](row)][1],("abcdefghijk",""))
        self.assertFalse(lookup(dict(row,driveId="differentid")))
        self.assertFalse(lookup(dict(row,url=row["url"].replace("/d/","/dl/"))))
    def test_stage_provenance_and_conflict(self):
        k=("bot","1","https://drive.google.com/file/d/abcdefghij/view","")
        ident=("abcdefghij","")
        old={"size":10,"durationMs":0}
        r=record_response(k,ident,old,{},{"size":10,"date":123,"providerDurationMs":456},1000)
        self.assertTrue(r["metadataVerified"])
        self.assertEqual(r["driveFileId"],ident[0])
        self.assertEqual(r["date"],123)
        self.assertNotIn("durationMs",r)
        conflict=record_response(k,ident,old,r,{"size":20,"date":123},2000)
        self.assertTrue(conflict["contentConflict"])
        self.assertFalse(conflict["metadataVerified"])
        self.assertNotIn("date",conflict)
    def test_retry_after_date(self):
        self.assertEqual(retry_deadline("Thu, 01 Jan 1970 00:02:00 GMT",0,60),120000)
    def test_no_credential_is_explicit(self):
        self.assertEqual(authenticated_session("",""),(None,"not_configured"))
        with self.assertRaises(ValueError):authenticated_session("",'{"type":"unsupported"}')
    def test_all_bot_rows_included(self):
        rows=[{"source":"bot","id":str(i),"url":"https://drive.google.com/file/d/abcdefghij"+str(i)+"/view","date":1} for i in range(3)]
        inv={"observations":[dict(rows[0],size=1,durationMs=1000),dict(rows[1],size=2)]}
        e=catalog_entries({"items":rows},inv)
        self.assertEqual(len(e),3)
        self.assertEqual(source_priority(e),{"bot"})
        self.assertEqual(build_report(e,{})["bot"]["existing_size"],2)
        self.assertEqual(build_report(e,{})["bot"]["verified_drive_created_date"],0)
    def test_redirect_identity_is_kept_separate(self):
        row={"source":"nigun","id":"x","url":"https://nigun.pages.dev/d/fixture"}
        attempt=dict(row,driveMetadataUrl="https://drive.google.com/file/d/abcdef123456/view")
        e=catalog_entries({"items":[row]},{"observations":[],"attempts":[attempt]})
        self.assertEqual(e[REC["key"](row)][1],("abcdef123456",""))
    def test_smaller_sources_first(self):
        rows=[{"source":s,"id":"1","url":"https://drive.google.com/file/d/abcdefghij"+str(i)+"/view"} for i,s in enumerate(("bot","news","shmil"))]
        e=catalog_entries({"items":rows},{"observations":[]})
        self.assertEqual(source_priority(e),{"news","shmil"})

if __name__=="__main__":main()
