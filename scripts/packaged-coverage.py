"""Audit the deliverable and reject loss of a compatible measured field."""
import collections
import gzip
import json
import subprocess
import sqlite3
import sys
import tempfile
import zipfile
from pathlib import Path

fields = ("title", "artist", "album", "date", "dateKind", "url", "type",
          "size", "durationMs", "bitrateKbps", "sampleRateHz", "channels", "codec", "md5")
counts = collections.defaultdict(collections.Counter)
seed = Path("catalog-seed/file-details-20261203.json.gz")
with gzip.open(seed) as stream:
    inventory = {(r["source"], r["id"], r["url"], r.get("revision", "")): r
                 for r in json.load(stream)["observations"]}
def file_identity(r):
    return (r["source"], r["id"], r["url"], r.get("revision", ""))

prior_bytes = subprocess.check_output(["git", "show", "HEAD:" + seed.as_posix()])
prior = {file_identity(r): r for r in json.loads(gzip.decompress(prior_bytes))["observations"]}
changes = collections.defaultdict(collections.Counter)
remaining = set(prior)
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
        remaining.discard(key)
        previous = prior.get(key, {})
        changed_file = any(previous.get(f) and row.get(f) and previous[f] != row[f]
                           for f in ("size", "md5"))
        for field in ("size", "durationMs", "md5", "bitrateKbps", "sampleRateHz", "channels", "codec"):
            if row.get(field) and not previous.get(field):
                changes[source]["added_" + field] += 1
            if previous.get(field) and not row.get(field):
                if not changed_file:
                    raise ValueError(f"Lost retained {field} for {source}/{identity}")
                changes[source]["lost_on_changed_file_" + field] += 1
        for field in ("size", "durationMs", "md5", "bitrateKbps", "sampleRateHz", "channels", "codec"):
            if expected.get(field) and not row.get(field):
                raise ValueError(f"Lost verified {field} for {source}/{identity}")
            if field in ("size", "durationMs", "md5") and expected.get(field) and row.get(field) != expected[field]:
                raise ValueError(f"Packaged {field} differs from exact verified value for {source}/{identity}")
        row["type"] = row.get("mime", "audio/mpeg")
        counter = counts[source]
        counter["rows"] += 1
        for field in ("size", "durationMs", "bitrateKbps", "sampleRateHz", "channels"):
            record = row.get("fileEvidence", {}).get(field)
            if record:
                if len(record)!=3 or record[0]!=row.get(field) or not record[1] or record[2]<=0:
                    raise ValueError(f"Invalid field provenance for {source}/{identity}/{field}")
                counter[field + "_with_provenance"] += 1
        for field in fields:
            counter[field] += int(bool(row.get(field)))
    db.close()
for source, *_ in remaining:
    changes[source]["previous_identity_or_revision_absent"] += 1
print(json.dumps({"coverage": counts, "changes_from_committed_inventory": changes},
                 indent=2, sort_keys=True))
