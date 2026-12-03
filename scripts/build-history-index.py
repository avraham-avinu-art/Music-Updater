"""Index the downloaded monthly source cards and the complete Music Shmil JSON catalog."""
import argparse
import calendar
import gzip
import json
import re
import sqlite3
import tempfile
import unicodedata
from pathlib import Path
from lxml import html, etree

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("months", type=Path)
parser.add_argument("shmil_page", type=Path)
parser.add_argument("output", type=Path)
args = parser.parse_args()

def normalized(value):
    decomposed = unicodedata.normalize("NFKD", value).lower()
    return " ".join("".join(c if c.isalnum() else " " for c in decomposed
                            if not unicodedata.category(c).startswith("M")).split())

with tempfile.TemporaryDirectory() as work:
    db_path = Path(work) / "history.db"
    db = sqlite3.connect(db_path)
    db.executescript("CREATE TABLE records(source TEXT, month TEXT, words TEXT, payload TEXT);"
                     "CREATE TABLE complete(source TEXT, month TEXT, PRIMARY KEY(source,month));")
    for source in ("news", "nigun"):
        for path in sorted(args.months.glob(source + "-????-??")):
            month = path.name[len(source)+1:]
            content = path.read_text()
            nodes = html.fragments_fromstring(content) if content else []
            for node in nodes:
                if not isinstance(node, etree._Element):
                    raise ValueError(f"Unexpected card in {path}")
                words = (node.get("data-title", "") + " " + node.get("data-artist", "") +
                         " " + node.text_content())
                db.execute("INSERT INTO records VALUES(?,?,?,?)",
                           (source, month, normalized(words), etree.tostring(node, encoding="unicode", method="html")))
            if source == "news" or (args.months / "nigun-complete").exists():
                db.execute("INSERT INTO complete VALUES(?,?)", (source, month))
    page = args.shmil_page.read_text()
    match = re.search(r"(?:let|const|var)\s+songsData\s*=\s*", page)
    records = json.JSONDecoder().raw_decode(page[match.end():])[0]
    for item in records:
        date = (item.get("created_at") or item.get("update_date") or "")[:7]
        words = normalized(str(item.get("title") or "") + " " + str(item.get("artist") or ""))
        db.execute("INSERT INTO records VALUES(?,?,?,?)",
                   ("shmil", date, words, json.dumps(item, ensure_ascii=False, separators=(",", ":"))))
    db.executescript("CREATE INDEX source_month ON records(source,month); ANALYZE;")
    db.commit()
    print(db.execute("SELECT source,count(*),min(month),max(month) FROM records GROUP BY source").fetchall())
    assert db.execute("PRAGMA integrity_check").fetchone() == ("ok",)
    db.close()
    args.output.write_bytes(gzip.compress(db_path.read_bytes(), compresslevel=9, mtime=0))
