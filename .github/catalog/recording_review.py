"""Review recording-level evidence without overwriting file-specific claims."""
import collections
import json
import pathlib
import re
import sqlite3
import sys
import unicodedata


def normalized(text):
    return " ".join(re.findall(r"[^\W_]+", unicodedata.normalize("NFKC", text).casefold()))


def credits(rows):
    # Each source votes once. A shared exact file also gets only one vote.
    sources = collections.defaultdict(set)
    names = {}
    for group, row in rows:
        credit = (row.get("artist") or "").strip()
        key = normalized(credit)
        if key:
            sources[row["source"]].add((group, key))
            names.setdefault(key, credit)
    files = collections.defaultdict(set)
    for entries in sources.values():
        if len({key for _, key in entries}) != 1:
            continue
        group, key = min(entries)
        files[group].add(key)
    votes = collections.Counter(next(iter(v)) for v in files.values() if len(v) == 1)
    if not votes:
        return None, "unresolved"
    winner, count = votes.most_common(1)[0]
    if sum(votes.values()) == 1:
        return names[winner], "single"
    if count * 2 > sum(votes.values()):
        return names[winner], "majority"
    # Only choose a credit actually observed, never fabricate a combination.
    tokens = {key: set(key.split()) for key in votes}
    score = {key: sum(n * len(words & tokens[k]) / len(words | tokens[k])
                      for k, n in votes.items()) for key, words in tokens.items()}
    best = [k for k in votes if abs(score[k]-max(score.values())) < 1e-8]
    return (names[best[0]], "overlap") if len(best)==1 else (None, "unresolved")


def audit(db):
    if db.execute("pragma quick_check").fetchone() != ("ok",):
        raise ValueError("Packaged catalog failed SQLite verification")
    groups = collections.defaultdict(list)
    for smart, exact, raw in db.execute(
        "SELECT smart_group,exact_group,item FROM items JOIN catalog_duplicate_index USING(source,id) ORDER BY smart_group,source,id"
    ):
        row = json.loads(raw)
        groups[smart].append((exact, {k: row.get(k) for k in ("id","source","artist","durationMs","size")}))
    if sum(map(len,groups.values())) != db.execute("select count(*) from items").fetchone()[0]:
        raise ValueError("Incomplete recording membership")
    disputes, singles, differences = [], [], []
    for group, rows in groups.items():
        ids = [[r["source"],r["id"]] for _,r in rows]
        if len({s for s,_ in ids}) == 1:
            singles.append(ids)
        if len(rows)<2:
            continue
        durations = [r["durationMs"] for _,r in rows if (r["durationMs"] or 0)>0]
        if durations and max(durations)-min(durations)>5000:
            differences.append(dict(group=group,spanMs=max(durations)-min(durations),
                                    sameFile=len({e for e,_ in rows})==1,files=[r for _,r in rows]))
        if len({normalized(r["artist"]) for _,r in rows if r["artist"]}) > 1:
            value, reason = credits(rows)
            disputes.append(dict(group=group,members=ids,candidate=value,basis=reason))
    return dict(groups=len(groups),durationReview=differences,creditReview=disputes,singleSource=singles)


if __name__=="__main__":
    with sqlite3.connect(pathlib.Path(sys.argv[1]).resolve().as_uri()+"?mode=ro",uri=True) as db:
        report=audit(db)
    pathlib.Path(sys.argv[2]).write_text(json.dumps(report,ensure_ascii=False),encoding="utf-8")
    print({k:len(v) if isinstance(v,list) else v for k,v in report.items()})
    if report["durationReview"]:
        print("::warning::Review recording groups over five seconds apart. Check reviewed links and file identities before splitting.")
