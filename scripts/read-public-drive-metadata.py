"""Read public file metadata using Drive files.get without downloading audio."""
import datetime as dt
import gzip
import hashlib
import http.client
import json
import os
import pathlib
import re
import time
import urllib.parse


def parse(row, data):
    if data.get("id") != row["driveId"] or not data.get("mimeType","").startswith("audio/"):
        return None
    size = int(data.get("size") or 0)
    if not 0 < size <= 1024**3 or row.get("size") not in (0, None, size):
        return None
    if row.get("md5") and row["md5"] != data.get("md5Checksum"):
        return None
    checked = int(time.time()*1000)
    result = dict(id=row["id"], revision=row.get("revision",""), size=size,
                  catalogUrlSha256=hashlib.sha256(row["url"].encode()).hexdigest(), checkedAt=checked)
    for field in ("createdTime","modifiedTime"):
        if data.get(field):
            value = dt.datetime.fromisoformat(data[field].replace("Z","+00:00"))
            stamp = int(value.timestamp()*1000)
            if value.tzinfo and 0 < stamp <= checked:
                result[field] = stamp
    return result


def main():
    key = os.environ.get("DRIVE_KEY")
    if not key:
        print("Drive API key unavailable")
        return
    path = pathlib.Path("reports/drive-public-api.json")
    state = json.loads(path.read_text()) if path.exists() else {"records":{}, "retry":{}}
    with gzip.open("input.json.gz") as f:
        rows = json.load(f)["items"]
    count = 0
    start = time.monotonic()
    for row in rows:
        if row["source"]!="bot" or (row.get("size") and row.get("dateKind") not in ("unknown","archive-month")):
            continue
        i = row.get("driveId","")
        u = urllib.parse.urlsplit(row["url"])
        if not re.fullmatch("[a-zA-Z0-9_-]{15,100}",i) or u.netloc!="drive.usercontent.google.com" or urllib.parse.parse_qs(u.query).get("id")!=[i]:
            continue
        ident = row["id"]+"-"+hashlib.sha256(row["url"].encode()).hexdigest()
        if ident in state["records"] or state["retry"].get(ident,0)>time.time():
            continue
        if count>=500 or time.monotonic()-start>720:
            break
        c = http.client.HTTPSConnection("www.googleapis.com",timeout=15)
        try:
            c.request("GET","/drive/v3/files/"+i+"?fields=id,createdTime,modifiedTime,size,mimeType,md5Checksum",headers={"X-Goog-Api-Key":key})
            r = c.getresponse()
            count += 1
            if r.status not in (200,404):
                error = json.loads(r.read(16384)).get("error",{})
                reasons = [item.get("reason","") for group in ("details","errors")
                           for item in error.get(group,[]) if isinstance(item,dict)]
                known = {"SERVICE_DISABLED","API_KEY_SERVICE_BLOCKED","API_KEY_INVALID",
                         "API_KEY_IP_ADDRESS_BLOCKED","API_KEY_HTTP_REFERRER_BLOCKED",
                         "accessNotConfigured","dailyLimitExceeded","rateLimitExceeded",
                         "userRateLimitExceeded","forbidden","insufficientFilePermissions"}
                print("Stopped on HTTP",r.status,sorted(known.intersection(reasons)))
                break
            value = parse(row,json.loads(r.read(16384))) if r.status==200 else None
            if value:
                state["records"][ident] = value
                state["retry"].pop(ident,None)
            else:
                state["retry"][ident] = int(time.time())+86400
        except (OSError,ValueError,http.client.HTTPException):
            break
        finally:
            c.close()
        time.sleep(.25)
    print("Requests",count,"verified cumulative",len(state["records"]))
    if state["records"] or state["retry"]:
        path.write_text(json.dumps(state,indent=1,sort_keys=True)+"\n")


if __name__=="__main__":
    main()
