from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode, quote
from urllib.request import Request, urlopen
from time import sleep
import hashlib, json
root = Path("evidence"); root.mkdir(exist_ok=True)
records = []
def get(name, url):
    for attempt in range(3):
        try:
            request = Request(url, headers={"User-Agent": "Music-Updater catalog research/1.0"})
            with urlopen(request, timeout=35) as response:
                data = response.read(8 * 1024 * 1024 + 1)
            if len(data) > 8 * 1024 * 1024: raise ValueError("Catalog too large")
            break
        except OSError:
            if attempt == 2: raise
            sleep(2 ** attempt)
    (root / name).write_bytes(data)
    records.append(dict(name=name, url=url, size=len(data), sha256=hashlib.sha256(data).hexdigest(),
                        readAt=datetime.now(timezone.utc).isoformat()))
    return data
offset = 0
for i in range(64):
    params = urlencode(dict(sort="new", f="all", offset=offset, limit=30, **{"from":"2026-11-11","to":"2026-12-01"}))
    page = json.loads(get(f"nigun-{i:02}.json", "https://nigun.pages.dev/api/songs?" + params))
    if page["done"]: break
    if not 0 < page["count"] <= 30: raise ValueError("Non-advancing public page")
    offset += page["count"]
else: raise RuntimeError("Incomplete Nigun catalog")
for month in ("11", "12"):
    get("news-" + month + ".html", "https://newsmusic.blogspot.com/2026/" + month + "/")
get("shmil.html","https://music.newsupdates.click/")
get("bot.html","https://shir-bot.ze-kal.top/archive/" + quote("כסלו-תשפז") + "/")
(root / "observations.json").write_text(json.dumps(records,indent=2)+"\n")
