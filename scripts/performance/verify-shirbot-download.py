#!/usr/bin/env python3
# Exact public download route used by SourceRepository.transferAddress.
# One existing public sample; no alternate endpoint on denial.
import urllib.request,urllib.error,urllib.parse,tempfile,json,re,os,subprocess,pathlib
headers={"User-Agent":"Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0","Accept-Encoding":"identity"}
# The source's current public feed and download handler were inspected
# in 48355901139. Check the same serial, with the current Drive id.
feed="https://shir-bot.ze-kal.top/assets/data/new_songs.json"
with urllib.request.urlopen(urllib.request.Request(feed,headers=headers),timeout=20) as r:
    rows=json.load(r)
row=next(x for x in rows if str(x["serial"])=="72784")
ident=row["driveId"]
assert re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ident)
url="https://drive.google.com/uc?export=download&id="+ident
class DriveRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,h,newurl):
        target=urllib.parse.urlsplit(newurl)
        host=target.hostname or ""
        if target.scheme!="https" or not(host in ("drive.google.com","drive.usercontent.google.com","docs.google.com","googleusercontent.com") or host.endswith(".googleusercontent.com")):
            raise urllib.error.HTTPError(req.full_url,code,"Unexpected redirect destination",h,None)
        print("Redirect",code,host,flush=True)
        return super().redirect_request(req,fp,code,msg,h,newurl)
opener=urllib.request.build_opener(DriveRedirect())
try:
    with opener.open(urllib.request.Request(url,headers=headers),timeout=30) as r:
        kind=r.headers.get("Content-Type","").split(";")[0].lower()
        expected=r.headers.get("Content-Length")
        print("DOWNLOAD_RESPONSE",r.status,kind,"length",expected,"host",urllib.parse.urlsplit(r.url).hostname,flush=True)
        if kind not in ("audio/mpeg","audio/mp3","application/octet-stream","binary/octet-stream"):
            if kind=="text/html":
                from html.parser import HTMLParser
                class Visible(HTMLParser):
                    def __init__(self):super().__init__();self.ignore=0;self.text=[];self.forms=0
                    def handle_starttag(self,tag,attrs):
                        if tag in ("script","style"):self.ignore+=1
                        if tag=="form":self.forms+=1
                    def handle_endtag(self,tag):
                        if tag in ("script","style"):self.ignore=max(0,self.ignore-1)
                    def handle_data(self,data):
                        if not self.ignore:self.text.append(data)
                p=Visible();p.feed(r.read(16384).decode("utf-8","replace"))
                msg=" ".join(" ".join(p.text).split())
                # Do not log form fields, redirect tokens or cookies.
                print("DRIVE_PAGE",msg[:600],"forms",p.forms,flush=True)
            print("No audio response; do not retry or bypass any warning/denial.",flush=True)
            raise SystemExit(2)
        if expected and int(expected)>64*1024*1024:raise SystemExit("Sample exceeds bounded transfer size")
        with tempfile.TemporaryDirectory() as td:
            p=pathlib.Path(td)/"sample.mp3"
            count=0
            with p.open("wb") as f:
                while True:
                    block=r.read(65536)
                    if not block:break
                    count+=len(block)
                    if count>64*1024*1024:raise SystemExit("Sample exceeds bounded transfer size")
                    f.write(block)
            if expected and count!=int(expected):raise SystemExit("Truncated transfer")
            if count==0:raise SystemExit("Empty response")
            probe=subprocess.run(["ffprobe","-v","error","-select_streams","a:0","-show_entries","stream=codec_type","-of","json",str(p)],capture_output=True,text=True)
            if probe.returncode or not json.loads(probe.stdout).get("streams"):
                raise SystemExit("Response was not decodable audio")
            print("DOWNLOAD_VERIFIED",count,"bytes; actual audio stream confirmed; temporary file deleted on exit",flush=True)
except urllib.error.HTTPError as e:
    print("DOWNLOAD_DENIED",e.code,urllib.parse.urlsplit(e.url).hostname,"No alternate endpoint or retry.",flush=True)
    raise SystemExit(3)
