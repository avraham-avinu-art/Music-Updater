#!/usr/bin/env python3
# Exact public download route used by SourceRepository.transferAddress.
# One existing public sample; no alternate endpoint on denial.
import urllib.request,urllib.error,urllib.parse,tempfile,json,re,os,subprocess,pathlib
headers={"User-Agent":"Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0","Accept-Encoding":"identity"}
# Select one eligible audio record before any media request. A historical
# serial may have been removed or no longer carry a Drive id. Do not change
# samples or endpoints after a denied media request.
def eligible(row):
    if not isinstance(row,dict): return False
    ident=row.get("driveId")
    if not isinstance(ident,str) or not re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ident): return False
    name=str(row.get("name") or "").strip()
    filename=str(row.get("fileName") or name).strip()
    mime=str(row.get("mimeType") or row.get("mime") or "").lower().split(";")[0].strip()
    if not name or (mime and not (mime.startswith("audio/") or mime in ("application/octet-stream","binary/octet-stream"))): return False
    if any(re.search(r"\.(?:mp4|m4v|webm|mkv|avi|mov|wmv|flv|3gp|zip|rar|7z|jpe?g|png|gif|webp|bmp|pdf|txt|nfo|docx?|m3u8?)$",s,re.I) for s in (name,filename)): return False
    key=row.get("resourceKey") or ""
    if not isinstance(key,str) or (key and not re.fullmatch(r"[A-Za-z0-9_-]{1,200}",key)): return False
    try:
        if int(row.get("size") or row.get("sizeBytes") or 0)>64*1024*1024: return False
    except (TypeError,ValueError): return False
    return True

def explicit_audio(row):
    return str(row.get("mimeType") or row.get("mime") or "").lower().startswith("audio/") or any(
        re.search(r"\.(?:mp3|m4a|aac|wav|flac|ogg|opus|wma|aiff?)$",str(row.get(k) or ""),re.I) for k in ("fileName","name"))

def serial(row):
    value=str(row.get("serial") or "")
    return int(value) if re.fullmatch(r"\d{1,12}",value) else -1

row=None
for feed_name in ("new_songs.json","all_songs.json"):
    feed="https://shir-bot.ze-kal.top/assets/data/"+feed_name
    with urllib.request.urlopen(urllib.request.Request(feed,headers=headers),timeout=20) as r:
        if urllib.parse.urlsplit(r.url).hostname!="shir-bot.ze-kal.top": raise RuntimeError("Unexpected feed origin")
        raw=r.read(32*1024*1024+1)
        if len(raw)>32*1024*1024: raise RuntimeError("Oversized feed")
        rows=json.loads(raw)
    if not isinstance(rows,list): raise RuntimeError("Unexpected public feed shape")
    candidates=[x for x in rows if eligible(x)]
    if candidates:
        row=max(candidates,key=lambda x:(explicit_audio(x),serial(x)))
        print("SAMPLE_SELECTED",feed_name,"serial",serial(row),"eligible",len(candidates),flush=True)
        break
if row is None: raise SystemExit("No eligible current public audio record")
ident=row["driveId"]
params={"export":"download","id":ident}
if row.get("resourceKey"): params["resourcekey"]=row["resourceKey"]
url="https://drive.google.com/uc?"+urllib.parse.urlencode(params)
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
            probe=subprocess.run(["ffprobe","-v","error","-show_entries","stream=codec_type:stream_disposition=attached_pic","-of","json",str(p)],capture_output=True,text=True)
            if probe.returncode: raise SystemExit("Response was not decodable audio")
            streams=json.loads(probe.stdout).get("streams",[])
            if not any(s.get("codec_type")=="audio" for s in streams) or any(s.get("codec_type")=="video" and not s.get("disposition",{}).get("attached_pic") for s in streams):
                raise SystemExit("Response is not an audio-only recording")
            print("DOWNLOAD_VERIFIED",count,"bytes; actual audio stream confirmed; temporary file deleted on exit",flush=True)
except urllib.error.HTTPError as e:
    print("DOWNLOAD_DENIED",e.code,urllib.parse.urlsplit(e.url).hostname,"No alternate endpoint or retry.",flush=True)
    raise SystemExit(3)
