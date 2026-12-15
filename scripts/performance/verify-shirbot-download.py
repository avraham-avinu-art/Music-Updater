#!/usr/bin/env python3
# Exact public download route used by SourceRepository.transferAddress.
# One existing public sample; no alternate endpoint on denial.
import urllib.request,urllib.error,urllib.parse,tempfile,json,re,os,subprocess,pathlib
headers={"User-Agent":"Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0","Accept-Encoding":"identity"}
# Selection is performed by the production archive parser on the build host.
# Never select a replacement sample after a media denial.
import sys,hashlib
if len(sys.argv)!=2: raise SystemExit("Expected production parser sample manifest")
row=json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
if row.get("sourceSha")!=os.environ.get("GITHUB_SHA") or not row.get("parsedRows",0)>0:
    raise SystemExit("Wrong or empty sample provenance")
ident=row["driveId"]
key=row.get("resourceKey","")
if not re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ident) or (key and not re.fullmatch(r"[A-Za-z0-9_-]{1,200}",key)):
    raise SystemExit("Invalid production sample identity")
params={"export":"download","id":ident}
if key:params["resourcekey"]=key
url=row["address"]
if url!="https://drive.google.com/uc?"+urllib.parse.urlencode(params):
    raise SystemExit("Production transfer address differs from expected public route")
preview_bytes=row.get("previewBytes")
if type(preview_bytes) is not int or not 0<preview_bytes<=64*1024*1024:
    raise SystemExit("No exact identity-verified public preview size")
print("SAMPLE_SELECTED",row["month"],"serial",row["serial"],"production_rows",row["parsedRows"],"preview_bytes",preview_bytes,flush=True)
class DriveRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,h,newurl):
        target=urllib.parse.urlsplit(newurl)
        host=target.hostname or ""
        if target.scheme!="https" or target.username is not None or target.password is not None or target.port not in (None,443) or not(host in ("drive.google.com","drive.usercontent.google.com","docs.google.com","googleusercontent.com") or host.endswith(".googleusercontent.com")):
            raise urllib.error.HTTPError(req.full_url,code,"Unexpected redirect destination",h,None)
        print("Redirect",code,host,flush=True)
        return super().redirect_request(req,fp,code,msg,h,newurl)
opener=urllib.request.build_opener(DriveRedirect())
try:
    with opener.open(urllib.request.Request(url,headers=headers),timeout=30) as r:
        kind=r.headers.get("Content-Type","").split(";")[0].lower()
        expected=r.headers.get("Content-Length")
        print("DOWNLOAD_RESPONSE",r.status,kind,"length",expected,"host",urllib.parse.urlsplit(r.url).hostname,flush=True)
        if r.status!=200 or r.headers.get("Content-Range"): raise SystemExit("Unexpected incomplete media response")
        if not (kind.startswith("audio/") or kind in ("application/octet-stream","binary/octet-stream")):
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
        if expected and int(expected)!=preview_bytes:raise SystemExit("Transfer length differs from verified preview")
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
            if count!=preview_bytes:raise SystemExit("Transfer bytes differ from verified public preview")
            probe=subprocess.run(["ffprobe","-v","error","-show_entries","stream=codec_type:stream_disposition=attached_pic","-of","json",str(p)],capture_output=True,text=True)
            if probe.returncode: raise SystemExit("Response was not decodable audio")
            streams=json.loads(probe.stdout).get("streams",[])
            if not any(s.get("codec_type")=="audio" for s in streams) or any(s.get("codec_type")=="video" and not s.get("disposition",{}).get("attached_pic") for s in streams):
                raise SystemExit("Response is not an audio-only recording")
            sha=hashlib.sha256()
            with p.open("rb") as saved:
                for block in iter(lambda:saved.read(262144),b""):sha.update(block)
            print("DOWNLOAD_VERIFIED",count,"sha256",sha.hexdigest(),"bytes; actual audio stream confirmed; temporary file deleted on exit",flush=True)
except urllib.error.HTTPError as e:
    print("DOWNLOAD_DENIED",e.code,urllib.parse.urlsplit(e.url).hostname,"No alternate endpoint or retry.",flush=True)
    raise SystemExit(3)
