#!/usr/bin/env python3
"""Compare retained Shmil Drive 404 records to the current public site catalog.
No Drive requests, media requests, account access, or catalog writes.
"""
import collections,gzip,json,pathlib,re,sys,unittest,urllib.parse,urllib.request
from html.parser import HTMLParser
URL="https://music.newsupdates.click/"
MAX_BYTES=6*1024*1024
class PublicOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,headers,newurl):
        if headers.get("Retry-After") or not allowed(newurl):
            raise ValueError("Unapproved redirect or provider cooldown")
        return super().redirect_request(req,fp,code,msg,headers,newurl)
def allowed(url):
    u=urllib.parse.urlsplit(url)
    return u.scheme=="https" and u.hostname=="music.newsupdates.click" and u.port in (None,443) and not u.username and not u.password
class Scripts(HTMLParser):
    def __init__(self):
        super().__init__();self.inline=False;self.buffers=[]
    def handle_starttag(self,tag,attrs):
        if tag=="script":
            self.inline="src" not in dict(attrs)
            if self.inline:self.buffers.append([])
    def handle_data(self,data):
        if self.inline:self.buffers[-1].append(data)
    def handle_endtag(self,tag):
        if tag=="script":self.inline=False
def parse_catalog(html):
    p=Scripts();p.feed(html);found=[]
    for buffer in p.buffers:
        script="".join(buffer)
        for m in re.finditer(r"(?m)^[\t ]*(?:let|const|var)\s+songsData\s*=\s*",script):
            data,end=json.JSONDecoder().raw_decode(script[m.end():])
            if not script[m.end()+end:].lstrip().startswith(";") or not isinstance(data,list) or len(data)>20000:
                raise ValueError("Unexpected public catalog schema")
            if not all(isinstance(row,dict) and "id" in row and "title" in row and ("download_url" in row or "play_url" in row) for row in data):
                raise ValueError("Unexpected catalog row")
            found.append(data)
    if len(found)!=1 or not found[0]:raise ValueError("Exactly one nonempty public catalog required")
    return found[0]
def drive_identity(url):
    u=urllib.parse.urlsplit(str(url or ""))
    if u.scheme!="https" or u.hostname not in {"drive.google.com","drive.usercontent.google.com","docs.google.com"} or u.username or u.password:return None
    q=urllib.parse.parse_qs(u.query)
    match=re.search(r"/(?:file/)?d/([A-Za-z0-9_-]{10,200})(?:/|$)",u.path)
    ident=match.group(1) if match else (q.get("id") or [""])[0]
    if not re.fullmatch(r"[A-Za-z0-9_-]{10,200}",ident):return None
    return (ident,(q.get("resourcekey") or [""])[0])
def source_audio(url):
    u=urllib.parse.urlsplit(urllib.parse.urljoin(URL,str(url or "")))
    return allowed(u.geturl()) and bool(re.search(r"\.(?:mp3|m4a|aac|wav|ogg|opus|flac)$",u.path,re.I))
def audit(seed,progress,live):
    def key(r):return tuple(str(r.get(k,"")) for k in ("source","id","url","revision"))
    old={key(r):r for r in seed["items"] if r.get("source")=="shmil"}
    candidates=[r for r in progress["records"] if r.get("source")=="shmil" and r.get("status")=="http-404" and key(r) in old]
    index=collections.defaultdict(list)
    for r in live:index["shmil:"+str(r["id"])].append(r)
    rows=[]
    for attempt in candidates:
        prior=old[key(attempt)]
        same=index.get(prior["id"],[])
        old_id=drive_identity(prior.get("url"))
        rec={"id":prior["id"],"oldIdentityVerified":bool(old_id),"old404At":attempt.get("checkedAt"),"classification":"unknown"}
        if not old_id:rec["classification"]="unverified-old-link"
        elif not same:rec["classification"]="absent-from-current-site"
        elif len(same)!=1:rec["classification"]="ambiguous-source-id"
        else:
            row=same[0];links=[row.get(k,"") for k in ("download_url","play_url")]
            ids={v for u in links if (v:=drive_identity(u))}
            if old_id in ids:rec["classification"]="still-advertised-same-drive-link"
            elif any(i[0]==old_id[0] for i in ids):rec["classification"]="same-drive-id-resource-key-changed"
            elif ids or any(source_audio(u) for u in links):rec["classification"]="advertised-replacement-needs-verification"
            else:rec["classification"]="no-recognized-current-audio-link"
        rows.append(rec)
    return {"status":"compared-public-source","liveCatalogRows":len(live),"retained404Records":len(candidates),
            "byClassification":dict(collections.Counter(r["classification"] for r in rows)),
            "rows":rows,"driveRequests":0,"mediaRequests":0,"catalogModified":False}
class Tests(unittest.TestCase):
    def test_schema_and_identity(self):
        html='<script>const songsData = [{"id":1,"title":"sample","download_url":"x"}];</script>'
        self.assertEqual(parse_catalog(html)[0]["id"],1)
        url="https://drive.google.com/file/d/abcdefghijklmn/view"
        self.assertEqual(drive_identity(url),("abcdefghijklmn",""))
        self.assertIsNone(drive_identity("https://example.com/file/d/abcdefghijklmn/view"))
    def test_retained_link(self):
        u="https://drive.google.com/uc?id=abcdefghijklmn"
        old={"source":"shmil","id":"shmil:1","url":u,"revision":""}
        p={"records":[dict(old,status="http-404")]}
        self.assertEqual(audit({"items":[old]},p,[{"id":1,"download_url":u}])["byClassification"],{"still-advertised-same-drive-link":1})
        self.assertEqual(audit({"items":[old]},p,[{"id":1,"play_url":"https://music.newsupdates.click/files/a.mp3"}])["byClassification"],{"advertised-replacement-needs-verification":1})
        self.assertEqual(audit({"items":[old]},p,[{"id":2}])["byClassification"],{"absent-from-current-site":1})
def main():
    seed,progress,out=map(pathlib.Path,sys.argv[1:4])
    report={"status":"not-completed","driveRequests":0,"mediaRequests":0,"catalogModified":False}
    try:
        opener=urllib.request.build_opener(PublicOnly())
        with opener.open(urllib.request.Request(URL,headers={"User-Agent":"Music-Updater public catalog audit"}),timeout=25) as response:
            if response.headers.get("Retry-After"):raise ValueError("Provider cooldown")
            raw=response.read(MAX_BYTES+1)
            if len(raw)>MAX_BYTES:raise ValueError("Public catalog exceeds bounded size")
        report=audit(json.loads(gzip.decompress(seed.read_bytes())),json.loads(gzip.decompress(progress.read_bytes())),parse_catalog(raw.decode("utf-8","replace")))
    except Exception as e:
        report["stopped"]={"type":type(e).__name__,"message":str(e)[:250]}
    out.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
    print(json.dumps({k:v for k,v in report.items() if k!="rows"},ensure_ascii=False,indent=2))
    if report.get("stopped"):sys.exit(2)
if __name__=="__main__":
    if sys.argv[1]=="--self-test":unittest.main(argv=[sys.argv[0]])
    else:main()
