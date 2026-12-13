"""Resume size checks for public Drive files, starting with missing fields."""
import collections
import gzip
import hashlib
import http.client
import json
import pathlib
import re
import time
import urllib.parse

REPORT = pathlib.Path("observations/reports/drive-size-audit.json")


def digest(row):
    return hashlib.sha256(row["url"].encode()).hexdigest()


def inspect(row):
    i = row.get("driveId","")
    url = urllib.parse.urlsplit(row["url"])
    if url.scheme!="https" or url.hostname!="drive.usercontent.google.com" or url.path!="/download":
        return "invalid-id",0
    if not re.fullmatch("[a-zA-Z0-9_-]{15,100}",i) or urllib.parse.parse_qs(urllib.parse.urlsplit(row["url"]).query).get("id") != [i]:
        return "invalid-id",0
    c = http.client.HTTPSConnection("drive.google.com",timeout=15)
    try:
        path = "/file/d/"+i+"/view"
        c.request("GET",path)
        response = c.getresponse()
        if response.status == 404:
            return "not-found",0
        if response.status != 200:
            return "pause",0
        page = response.read(2000000).decode()
        if "recaptcha/api2/anchor" in page or "itemJson: " not in page:
            return "pause",0
        data = json.JSONDecoder().raw_decode(page.split("itemJson: ",1)[1])[0]
        if data[16] != "https://drive.google.com"+path or not (
                data[11] in ("application/zip","application/x-zip-compressed")
                if row.get("mime")=="application/zip" else data[11].startswith("audio/")):
            return "identity-or-type",0
        size = int(data[25][2])
        if not 0 < size <= 1024**3:
            return "invalid-size",0
        return ("missing" if not row["size"] else "match" if size==row["size"] else "different"),size
    except (ValueError,IndexError,TypeError,AttributeError):
        return "unreadable",0
    except (OSError,http.client.HTTPException):
        return "pause",0
    finally:
        c.close()


def run(rows,state,limit):
    rows = sorted((x for x in rows if x["source"]=="bot" or (
                      x["source"] in ("shmil","news") and not x["size"] and x.get("driveId"))),
                  key=lambda x:(bool(x["size"]),bool(x["durationMs"]),bool(x["date"])))
    records = state["records"]
    count = 0
    start = time.monotonic()
    for row in rows:
        if count>=limit or time.monotonic()-start>600 or time.time()<state.get("resume",0):
            break
        prev = records.get(row["id"],{})
        if (prev.get("catalogUrlSha256")==digest(row) and prev.get("catalogSize")==row["size"]
                and prev.get("revision","")==row.get("revision","")):
            continue
        status,size = inspect(row)
        count += 1
        if status=="pause":
            state["resume"] = int(time.time())+86400
            break
        records[row["id"]] = dict(id=row["id"],source=row["source"],revision=row.get("revision",""),
            catalogUrlSha256=digest(row),catalogSize=row["size"],viewerSize=size,
            checkedAt=int(time.time()*1000),status=status)
        time.sleep(3)
    state["counts"] = dict(collections.Counter(x["status"] for x in records.values()))
    state["total"] = len(rows)
    print("Requests",count,"results",state["counts"])


if __name__=="__main__":
    with gzip.open("input.json.gz") as f:
        rows = json.load(f)["items"]
    state = json.loads(REPORT.read_text()) if REPORT.exists() else {"records":{}}
    run(rows,state,150)
    REPORT.write_text(json.dumps(state,indent=1,sort_keys=True)+"\n")
