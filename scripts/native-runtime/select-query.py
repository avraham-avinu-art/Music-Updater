import collections,re,sqlite3,sys,tempfile,zipfile
from pathlib import Path
with tempfile.TemporaryDirectory() as tmp,zipfile.ZipFile(sys.argv[1]) as apk:
    path=Path(tmp)/"catalog.db"
    path.write_bytes(apk.read("assets/catalog-ready-20261203.db"))
    db=sqlite3.connect(path)
    words=collections.Counter()
    for (doc,) in db.execute("SELECT words FROM items WHERE source IN ('news','nigun','shmil','bot')"):
        words.update(set(re.findall(r"[a-z]{4,14}",(doc or "").lower())))
    choices=[(abs(n-180),w,n) for w,n in words.items() if n>=55 and w not in {"music","archive","download","audio","https"}]
    if not choices: raise RuntimeError("No suitable packaged catalog query")
    print(min(choices)[1])
