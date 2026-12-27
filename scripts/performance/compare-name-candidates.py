#!/usr/bin/env python3
"""Measure SQLite candidate transfer for normalized search fragments on a read-only catalog."""
import argparse
import pathlib
import sqlite3
import statistics
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("catalog", type=pathlib.Path)
args = parser.parse_args()
db = sqlite3.connect(args.catalog.resolve().as_uri() + "?mode=ro", uri=True)
sources = [row[0] for row in db.execute("SELECT DISTINCT source FROM items")]
base = "SELECT id,words,CASE WHEN substr(words,1,1)<>char(10) THEN item END FROM items WHERE source=?"
order = " ORDER BY start DESC,id"


def read(fragments):
    sql = base
    if fragments:
        sql += " AND (" + " OR ".join("instr(words,?)>0" for _ in fragments)
        sql += " OR substr(words,1,1)<>char(10))"
    return [(source, *row) for source in sources
            for row in db.execute(sql + order, (source, *fragments))]


full = read(())
for parts in [("לב",), ("כי",), ("live",), ("מלכ",), ("שו", "ואקי"), ("שמ", "חה"), ("של", "ומ")]:
    expected = [row for row in full if not row[2].startswith("\n") or any(part in row[2] for part in parts)]
    times = {(): [], parts: []}
    for trial in range(9):
        for key in ([(), parts] if trial % 2 else [parts, ()]):
            start = time.perf_counter()
            result = read(key)
            times[key].append((time.perf_counter() - start) * 1000)
            if result != (expected if key else full):
                raise AssertionError(f"Rows or ordering changed for {key}")
            del result
    print(f"{parts}: {len(full)} -> {len(expected)} rows, "
          f"median {statistics.median(times[()]):.1f} -> {statistics.median(times[parts]):.1f} ms")
