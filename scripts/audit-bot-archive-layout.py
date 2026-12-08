#!/usr/bin/env python3
"""Read only the public archive HTML and one published month. No media or login."""
import collections,json,re,urllib.parse,urllib.request,urllib.error
from bs4 import BeautifulSoup
BASE="https://shir-bot.ze-kal.top/"
def get(url):
    if urllib.parse.urlsplit(url).netloc!=urllib.parse.urlsplit(BASE).netloc:raise ValueError("Foreign archive origin")
    parts=urllib.parse.urlsplit(url)
    url=urllib.parse.urlunsplit((parts.scheme,parts.netloc,urllib.parse.quote(urllib.parse.unquote(parts.path),safe="/"),parts.query,""))
    with urllib.request.urlopen(urllib.request.Request(url,headers={"User-Agent":"MusicUpdater-ArchiveCompatibility/1.0","Accept":"text/html"}),timeout=20) as res:
        if res.status!=200 or urllib.parse.urlsplit(res.geturl()).netloc!=urllib.parse.urlsplit(BASE).netloc:raise ValueError("Unexpected archive response")
        raw=res.read(4*1024*1024+1)
        if len(raw)>4*1024*1024:raise ValueError("Archive HTML too large")
        return BeautifulSoup(raw,"html.parser")
def shape(doc):
    return {"headings":[{"tag":e.name,"text":e.get_text(" ",strip=True)[:80],"classes":e.get("class",[])} for e in doc.select("h1,h2,h3")[:25]],
            "archiveYearGroups":len(doc.select(".archive-year-group")),
            "lists":[{"tag":e.name,"classes":e.get("class",[]),"id":e.get("id",""),"children":len(e.find_all(recursive=False))} for e in doc.select("tbody,table,ul,[class*=song-list],[class*=archive]")[:45]],
            "scriptPaths":[urllib.parse.urlsplit(urllib.parse.urljoin(BASE,e["src"])).path for e in doc.select("script[src]") if urllib.parse.urlsplit(urllib.parse.urljoin(BASE,e["src"])).netloc==urllib.parse.urlsplit(BASE).netloc],
            "inlineJson":[{"id":e.get("id",""),"type":e.get("type",""),"length":len(e.get_text())} for e in doc.select("script:not([src])") if e.get_text().strip()],
            "dataAttributeCounts":dict(collections.Counter(k for e in doc.find_all(True) for k in e.attrs if k.startswith("data-")).most_common(35)),
            "legacySongRows":len(doc.select("tbody.songs-list tr[data-song-serial][data-drive-id]")),
            "songRowShape":[{"tag":e.name,"attrs":sorted(e.attrs),"children":[{"tag":n.name,"attrs":sorted(n.attrs),"classes":n.get("class",[])} for n in e.find_all(recursive=False)[:12]]} for e in doc.select("[data-song-serial],[data-serial],[data-song-id],[data-drive-id]")[:3]]}
report={}
try:
    doc=get(BASE+"archive/")
    links=[]
    for e in doc.select("a[href]"):
        u=urllib.parse.urljoin(BASE,e["href"]);p=urllib.parse.urlsplit(u)
        if p.netloc==urllib.parse.urlsplit(BASE).netloc and re.fullmatch(r"/archive/[^/]+/?",p.path) and not p.query:
            links.append((e.get_text(" ",strip=True),u,e.get("class",[]),[{"tag":n.name,"classes":n.get("class",[])} for n in list(e.parents)[:3]]))
    report["index"]={**shape(doc),"monthLinks":[{"label":v[0],"path":urllib.parse.unquote(urllib.parse.urlsplit(v[1]).path),"classes":v[2],"parents":v[3]} for v in links[:24]],"monthCount":len(links)}
    if links:
        label,url,_,_=next((v for v in links if "link-card" in v[2]),links[0])
        month=get(url)
        report["firstMonth"]={"label":label,**shape(month)}
        report["firstMonth"]["recordControls"]=[{"tag":e.name,"classes":e.get("class",[]),"attributes":sorted(e.attrs),"path":urllib.parse.urlsplit(urllib.parse.urljoin(BASE,e.get("href",""))).path[:120] if e.has_attr("href") else None} for e in month.select("tr a[href],tr button,[class*=song] a[href],[class*=song] button")[:14]]
    report["status"]="inspected"
except urllib.error.HTTPError as e:report.update(status="provider-error",httpStatus=e.code)
except Exception as e:report.update(status="error",errorType=type(e).__name__)
print(json.dumps(report,ensure_ascii=False,indent=2))
open("bot-archive-layout-report.json","w").write(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
