"""Audit every public catalog identity. Keep only measurement data between jobs."""
import argparse
import collections
import gzip
import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import time
import urllib.parse

import requests
from bs4 import BeautifulSoup

probe = runpy.run_path("scripts/enrich-catalog-file-info.py")
recover = runpy.run_path("scripts/recover-file-inventory.py")
seed = Path("catalog-seed")
catalog = json.loads(gzip.decompress((seed / "verified-live.json.gz").read_bytes()))["items"]
inventory = seed / "file-details-20261203.json.gz"
prior = recover["load_gzip"](inventory.read_bytes())
key = recover["key"]
rows = sorted({key(r): r for r in catalog}.values(), key=key)
session = requests.Session()

def measure(row):
    url = row["url"]
    for _ in range(7):
        probe["safe_url"](url)
        with session.get(url, stream=True, allow_redirects=False, timeout=(10,25)) as response:
            if response.is_redirect:
                url = urllib.parse.urljoin(url,response.headers["Location"])
                continue
            response.raise_for_status()
            if "text/html" in response.headers.get("Content-Type","").lower():
                if row["source"]!="bot":raise ValueError("html-response")
                html = response.raw.read(256*1024,decode_content=True)
                form = BeautifulSoup(html,"html.parser").select_one("form#download-form")
                if not form:raise ValueError("drive-no-public-download")
                params = {i["name"]: i.get("value","") for i in form.select("input[name]")}
                if params.get("id")!=row.get("driveId"):raise ValueError("drive-identity-mismatch")
                url = urllib.parse.urljoin(url,form["action"])+"?"+urllib.parse.urlencode(params)
                continue
            with tempfile.NamedTemporaryFile() as media:
                for block in response.iter_content(262144):
                    media.write(block)
                media.flush()
                size = media.tell()
                declared = response.headers.get("Content-Length")
                if declared and not response.headers.get("Content-Encoding") and size!=int(declared):
                    raise ValueError("incomplete-file")
                command = ["ffprobe","-v","error","-protocol_whitelist","file","-format_whitelist",
                           "mp3,mov,aac,flac,ogg,wav,asf,ape,matroska,amr","-select_streams","a:0",
                           "-show_entries","packet=duration_time","-of","csv=p=0",media.name]
                output = subprocess.run(command,capture_output=True,timeout=120,check=True)
                if output.stderr:raise ValueError("invalid-audio-packets")
                values = [line.partition(b",")[0] for line in output.stdout.splitlines() if line.strip()]
                if not values or any(v==b"N/A" for v in values):raise ValueError("missing-packet-duration")
                duration = round(sum(float(v) for v in values)*1000)
                if not 0<duration<=86400000 or not size:raise ValueError("invalid-media-length")
                return {"size":size,"durationMs":duration,"method":"whole-audio-packets"}
    raise ValueError("redirect-limit")

def save(path, data):
    tmp=path.with_suffix(".tmp")
    tmp.write_bytes(gzip.compress(json.dumps(data,ensure_ascii=False,separators=(",",":")).encode(),mtime=0))
    tmp.replace(path)

def scan(part,count):
    out=Path(f"part-{part}.gz")
    data={"version":1,"observations":[],"attempts":[]}
    known={key(r):r for r in prior["observations"]}
    for row in rows[part::count]:
        old=known.get(key(row),{})
        base={k:row.get(k,"") for k in ("source","id","url","revision")}
        result={}
        status="previously-verified"
        if not old.get("size") or not old.get("durationMs"):
            try:
                result,status=probe["probe"](probe["Client"](40,12),row)
                result=result or {}
            except (OSError,ValueError,RuntimeError,probe["HostPaused"],probe["RequestLimit"]):status="metadata-unavailable"
            if not result.get("size") or not result.get("durationMs"):
                try:
                    result=measure(row)
                    status="verified"
                except requests.HTTPError as error:
                    status="http-"+str(error.response.status_code)
                    if error.response.status_code==429:time.sleep(60)
                except (OSError,ValueError,subprocess.SubprocessError,requests.RequestException) as error:
                    status=str(error)[:90] if isinstance(error,ValueError) else type(error).__name__
            if result:
                now=int(time.time()*1000)
                data["observations"].append(dict(base,**result,checkedAt=now,fieldEvidence={
                    f:[result[f],result["method"],now] for f in ("size","durationMs") if result.get(f)}))
        data["attempts"].append(dict(base,status=status,checkedAt=int(time.time()*1000)))
        if len(data["attempts"])%25==0:
            save(out,data)
            print(part,len(data["attempts"]),flush=True)
    save(out,data)

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--part",type=int)
    parser.add_argument("--parts",type=int,default=64)
    args=parser.parse_args()
    if args.part is not None:scan(args.part,args.parts)
    else:
        parts=[recover["load_gzip"](p.read_bytes()) for p in Path("parts").glob("part-*.gz")]
        checked={key(r) for p in parts for r in p["attempts"]}
        if checked!={key(r) for r in rows}:raise SystemExit(f"Incomplete audit: {len(checked)} of {len(rows)}")
        merged=recover["merge"](rows,[prior,*parts])
        save(inventory,merged)
        print("ALL_IDENTITIES",len(checked),"BOTH_FIELDS",sum(bool(r.get("size") and r.get("durationMs")) for r in merged["observations"]))
