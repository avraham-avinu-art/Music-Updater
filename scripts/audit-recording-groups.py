#!/usr/bin/env python3
"""Report suspicious splits without assigning labels or changing the catalog."""
import collections

import json
import pathlib
import re
import sqlite3
import sys


def audit(db):
    sizes = collections.defaultdict(list)
    dates = collections.defaultdict(list)
    frequency = collections.Counter()
    observations = []
    for raw, group in db.execute(
        "SELECT item,smart_group FROM items JOIN catalog_duplicate_index USING(source,id)"
    ):
        row = json.loads(raw)
        duration = row.get("durationMs", 0)
        if duration < 60000:
            continue
        words = set(re.findall("[א-תa-z]{2,}", (row.get("artist", "") + " " + row.get("title", "")).lower()
                               .translate(str.maketrans("ךםןףץ", "כמנפצ"))))
        words.difference_update("של את על כל עם מקהלת מחרוזת סט להקת תזמורת ווקאלי קליפ רשמי שיר חדש סינגל ישראל music official video live".split())
        frequency.update(words)
        observations.append((duration, group, row["source"], row["id"], row.get("size", 0),
                             row.get("date", 0) if row.get("dateKind") not in ("archive-arrival", "archive-month") else 0,
                             words))
    pairs = {}
    for duration, group, source, identity, size, date, words in sorted(observations):
        # Independent candidate paths. Keep only one representative per split.
        keys = [(sizes[size], 1000)] if size else []
        if date:
            bucket = date // 864000000
            keys.extend((dates[i], 500) for i in range(bucket-1, bucket+2))
        for candidates, limit in keys:
            for prev, other, src, oid, stamp, tokens in reversed(candidates):
                delta = duration - prev
                if delta > limit:
                    break
                if group == other:
                    continue
                common = words & tokens
                if limit == 500 and (abs(date-stamp) > 864000000 or len(common) < 2
                                     or not any(frequency[w] < 300 for w in common)):
                    continue
                key = tuple(sorted((group, other)))
                rank = (limit == 1000, len(common), -delta)
                if key not in pairs or rank > pairs[key][0]:
                    pairs[key] = rank, dict(left=[src, oid], right=[source, identity],
                                            sameMeasuredSize=limit == 1000, deltaMs=delta,
                                            sharedWords=len(common))
        item = duration, group, source, identity, date, words
        if size:
            sizes[size].append(item)
        if date:
            dates[bucket].append(item)
    return [value[1] for _, value in sorted(pairs.items())]


if __name__ == "__main__":
    path = pathlib.Path(sys.argv[1]).resolve()
    with sqlite3.connect(path.as_uri() + "?mode=ro", uri=True) as db:
        report = audit(db)
    pathlib.Path(sys.argv[2]).write_text(json.dumps(report, ensure_ascii=False), encoding="utf8")
    print("Recording group pairs for review:", len(report))
