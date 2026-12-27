#!/usr/bin/env python3
"""Fill missing fields only from a measured identical file, never title similarity."""
import collections
import gzip
import json
import pathlib
import re
import runpy
import sys
import unittest

recover=runpy.run_path("scripts/recover-file-inventory.py")
key=recover["key"]
ROOT=pathlib.Path("catalog-seed")

def checksum(value):
    return value.lower() if isinstance(value,str) and re.fullmatch(r"[0-9a-fA-F]{32}",value) else ""

def aliases(catalog, inventory):
    rows={key(r):r for r in catalog if r.get("source") in recover["SOURCES"] and r.get("url") and r.get("id")}
    known={key(r):r for r in inventory["observations"] if key(r) in rows and recover["valid_observation"](r)}
    by_identity=collections.defaultdict(set)
    groups={}
    for k,r in rows.items():
        current=known.get(k,{})
        keys=[("url",r["url"],r.get("revision",""))]
        digest=checksum(current.get("md5")) or checksum(r.get("md5"))
        if digest:keys.append(("md5",digest))
        groups[k]=keys
        for identity in keys:by_identity[identity].add(k)
    out=[]
    report=collections.defaultdict(collections.Counter)
    for k,row in rows.items():
        current=known.get(k,{})
        if current.get("size") and current.get("durationMs"):continue
        source=row["source"]
        fields={}
        evidence={}
        origins={}
        for identity in groups[k]:
            members=by_identity[identity]
            if len(members)<2:continue
            # Contradictory byte counts or hashes mean an alias is unsafe.
            sizes={known.get(i,{}).get("size") or rows[i].get("size") for i in members}
            sizes.discard(None);sizes.discard(0)
            digests={checksum(known.get(i,{}).get("md5")) or checksum(rows[i].get("md5")) for i in members}
            digests.discard("")
            if len(sizes)>1 or len(digests)>1:
                report[source]["conflicting_identity_groups"]+=1
                continue
            # For a mutable URL without a declared revision, require an exact
            # same known size on the target before transferring duration.
            mutable=identity[0]=="url" and not identity[2]
            for field in ("size","durationMs"):
                if current.get(field) or field in fields:continue
                if mutable and field=="durationMs" and not (current.get("size") or row.get("size")):
                    continue
                candidates=[(i,known[i]) for i in members if i!=k and i in known and known[i].get(field)]
                values={v[field] for _,v in candidates}
                if len(values)!=1:continue
                i, donor=max(candidates,key=lambda p:p[1]["checkedAt"])
                value=donor[field]
                if row.get(field) and row[field]!=value:continue
                record=donor.get("fieldEvidence",{}).get(field)
                observed_at=record[2] if isinstance(record,list) and len(record)==3 and record[0]==value else donor["checkedAt"]
                fields[field]=value
                evidence[field]=[value,"same-file-identity",observed_at]
                origins[field]={"source":i[0],"id":i[1],"proof":identity[0]}
                report[source]["recovered_"+field]+=1
        if fields:
            checked=max(r[2] for r in evidence.values())
            out.append(dict(zip(("source","id","url","revision"),k),**fields,method="same-file-identity",
                            checkedAt=checked,fieldEvidence=evidence,aliasOrigins=origins))
    return out,report

class Tests(unittest.TestCase):
    def row(self,id,**kw):
        return dict({"source":"bot","id":id,"url":"https://example.invalid/a","revision":"r1"},**kw)
    def observation(self,r,**kw):
        return dict(r,**{"size":1000,"durationMs":4000,"checkedAt":10,"method":"audio-header",**kw})
    def test_exact_url_revision(self):
        a,b=self.row("1"),self.row("2",source="shmil")
        out,_=aliases([a,b],{"observations":[self.observation(a)]})
        self.assertEqual(len(out),1)
        self.assertEqual(out[0]["durationMs"],4000)
        self.assertEqual(out[0]["aliasOrigins"]["durationMs"]["proof"],"url")
    def test_no_fuzzy_or_changed_revision(self):
        a,b=self.row("1",title="Same"),self.row("2",title="Same",revision="r2")
        self.assertEqual(aliases([a,b],{"observations":[self.observation(a)]})[0],[])
    def test_mutable_url_requires_size_for_duration(self):
        a,b=self.row("1",revision=""),self.row("2",revision="")
        out,_=aliases([a,b],{"observations":[self.observation(a)]})
        self.assertEqual(out[0]["size"],1000)
        self.assertNotIn("durationMs",out[0])
    def test_checksum_crosses_provider_urls(self):
        digest="abcdef0123456789abcdef0123456789"
        a,b=self.row("1",md5=digest),self.row("2",source="news",url="https://example.invalid/b",md5=digest)
        out,_=aliases([a,b],{"observations":[self.observation(a,md5=digest)]})
        self.assertEqual(out[0]["durationMs"],4000)
    def test_conflicting_byte_size_blocks_copy(self):
        a,b,c=self.row("1"),self.row("2"),self.row("3")
        self.assertEqual(aliases([a,b,c],{"observations":[self.observation(a),self.observation(b,size=2000)]})[0],[])

if __name__=="__main__":
    if "--self-test" in sys.argv:
        unittest.main(argv=[sys.argv[0]])
    else:
        catalog=json.loads(gzip.decompress((ROOT/"verified-live.json.gz").read_bytes()))["items"]
        target=ROOT/"file-details-20261203.json.gz"
        inventory=recover["load_gzip"](target.read_bytes())
        observations,report=aliases(catalog,inventory)
        # A prior route may no longer be advertised. Preserve its evidence,
        # but only the current catalog participates in alias matching.
        known=catalog+inventory["observations"]+inventory.get("attempts",[])
        merged=recover["merge"](known,[inventory,{"version":1,"observations":observations,"attempts":[]}])
        before={key(r):r for r in inventory["observations"]}
        after={key(r):r for r in merged["observations"]}
        for k,r in before.items():
            if k not in after or any(r.get(f) and r[f]!=after[k].get(f) for f in ("size","durationMs")):
                raise ValueError("Existing exact measurement changed")
        report={"by_source":report,"observations_recovered":len(observations)}
        pathlib.Path("exact-alias-report.json").write_text(json.dumps(report,indent=2,sort_keys=True),encoding="utf-8")
        if observations:
            temp=target.with_suffix(".incoming")
            temp.write_bytes(gzip.compress(json.dumps(merged,ensure_ascii=False,separators=(",",":")).encode(),compresslevel=9,mtime=0))
            temp.replace(target)
        print(json.dumps(report,indent=2,sort_keys=True))
