"""Audit the deliverable and reject loss of a compatible measured field."""
import collections
import gzip
import json
import sqlite3
import sys
import tempfile
import zipfile
from pathlib import Path

fields = ("title", "artist", "album", "date", "dateKind", "url", "type",
          "size", "durationMs", "quality", "md5")
counts = collections.defaultdict(collections.Counter)
seed = Path("catalog-seed/file-details-20261203.json.gz")
with gzip.open(seed) as stream:
    inventory = {(r["source"], r["id"], r["url"], r.get("revision", "")): r
                 for r in json.load(stream)["observations"]}
with tempfile.TemporaryDirectory() as temp, zipfile.ZipFile(sys.argv[1]) as apk:
    path = Path(temp, "catalog.db")
    path.write_bytes(apk.read("assets/catalog-ready-20261203.db"))
    db = sqlite3.connect(path)
    if db.execute("pragma quick_check").fetchone() != ("ok",):
        raise ValueError("Invalid packaged SQLite database")
    for source, identity, item, url, revision, size, duration, md5 in db.execute("""
        SELECT i.source,i.id,i.item,f.url,f.revision,f.size,f.duration_ms,f.observed_md5
        FROM items i LEFT JOIN catalog_file_info f USING(source,id)"""):
        row = json.loads(item)
        key = (source, identity, row.get("url", ""), row.get("revision", ""))
        if (url, revision) == key[2:]:
            for field, value in (("size", size), ("durationMs", duration), ("md5", md5)):
                if value:
                    row[field] = value
        expected = inventory.get(key, {})
        for field in ("size", "durationMs", "md5"):
            if expected.get(field) and not row.get(field):
                raise ValueError(f"Lost verified {field} for {source}/{identity}")
        row["type"] = row.get("mime", "audio/mpeg")
        counter = counts[source]
        counter["rows"] += 1
        for field in fields:
            counter[field] += int(bool(row.get(field)))
    db.close()
print(json.dumps(counts, indent=2, sort_keys=True))
