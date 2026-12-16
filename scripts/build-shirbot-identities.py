"""Bind previously measured Drive records to published ShirBot identities.
Input is a local copy of assets/data with search-index.json and r2/0..63.json.
No download tokens are retained. Run when the legacy search seed changes.
"""
import gzip
import json
import pathlib
import sqlite3
import sys
import re

public = pathlib.Path(sys.argv[1])
seed = pathlib.Path(__file__).resolve().parents[1] / 'catalog-seed'
index = json.loads((public / 'search-index.json').read_bytes())
legacy = {}
with sqlite3.connect(f"file:{seed}/bot-search-20261203.db?mode=ro", uri=True) as db:
    for row, in db.execute("select item from bot"):
        song = json.loads(row)
        legacy[str(song['serial'])] = song
entries = {}
for number in range(64):
    part = json.loads((public / 'r2' / f'{number}.json').read_bytes())
    if part.pop('revision') != index['revision']:
        raise ValueError('ShirBot revision changed during export')
    entries.update(part)
bindings = {}
for serial, name, album, artist, *_ in index['songs']:
    old = legacy.get(serial)
    if not old or old['name'] != name or old['singer'] != index['artists'][artist][0]:
        continue
    identity = entries[serial][0]
    if not re.fullmatch('[0-9a-f]{32}', identity):
        raise ValueError('Bad identity')
    bindings['s:'+serial] = [old['driveId'], identity, index['revision']]
if not bindings:
    raise ValueError('Empty migration')
out = seed / 'shirbot-identities.json.gz'
out.write_bytes(gzip.compress(json.dumps(bindings, sort_keys=True).encode(), mtime=0))
print(len(bindings))
