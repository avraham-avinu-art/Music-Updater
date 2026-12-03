"""Build a read-only SQLite search seed from the two public Shir Bot feeds."""
import argparse
import json
import sqlite3
import tempfile
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("all_songs", type=Path)
parser.add_argument("new_songs", type=Path)
parser.add_argument("output", type=Path)
args = parser.parse_args()
args.output.parent.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(dir=args.output.parent) as work:
    database = Path(work) / "seed.db"
    connection = sqlite3.connect(database)
    try:
        connection.execute("CREATE TABLE bot(drive_id TEXT PRIMARY KEY, item TEXT NOT NULL)")
        for feed in (args.all_songs, args.new_songs):
            rows = json.loads(feed.read_text(encoding="utf-8"))
            if not isinstance(rows, list) or not rows:
                raise ValueError(f"Empty or invalid feed: {feed}")
            for row in rows:
                if row.get("driveId") and row.get("name"):
                    connection.execute("INSERT OR REPLACE INTO bot VALUES(?,?)", (
                        row["driveId"], json.dumps(row, ensure_ascii=False, separators=(",", ":"))))
        connection.commit()
        if connection.execute("PRAGMA integrity_check").fetchone() != ("ok",):
            raise ValueError("SQLite integrity check failed")
    finally:
        connection.close()
    database.replace(args.output)
