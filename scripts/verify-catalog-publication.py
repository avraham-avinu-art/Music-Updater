#!/usr/bin/env python3
"""Do not publish a newly built APK after the validated public catalog changed."""
import argparse,collections,gzip,hashlib,json,pathlib,sys,unittest

def identities(raw):
    rows=json.loads(gzip.decompress(raw))["items"]
    keys={(r["source"],r["id"]) for r in rows}
    if len(keys)!=len(rows):raise ValueError("Duplicate catalog identity")
    return keys

def verify(built,latest,report):
    digest=hashlib.sha256(latest).hexdigest()
    if digest!=report["snapshotSha256"]:raise ValueError("Latest catalog provenance mismatch")
    current=identities(latest)
    previous=identities(built)
    if len(current)!=report["rows"]:raise ValueError("Latest catalog row count mismatch")
    if built!=latest:
        # Compare decoded documents, not gzip headers or JSON key ordering.
        # Any substantive change, including a filled duration/date or changed
        # catalog-wide evidence, still requires a fresh fully tested build.
        old_doc=json.loads(gzip.decompress(built))
        new_doc=json.loads(gzip.decompress(latest))
        if old_doc!=new_doc:
            added=collections.Counter(s for s,i in current-previous)
            missing=collections.Counter(s for s,i in previous-current)
            old_rows={(r["source"],r["id"]):r for r in old_doc["items"]}
            new_rows={(r["source"],r["id"]):r for r in new_doc["items"]}
            modified=collections.Counter()
            fields=collections.Counter()
            for key in current & previous:
                before,after=old_rows[key],new_rows[key]
                if before!=after:
                    modified[key[0]]+=1
                    fields.update(k for k in before.keys()|after.keys() if before.get(k)!=after.get(k) or (k in before)!=(k in after))
            changed_top=sorted(k for k in old_doc.keys()|new_doc.keys() if k!="items" and old_doc.get(k)!=new_doc.get(k))
            raise ValueError("STALE_CATALOG: newest validated input differs from APK build input; "
                             f"built={len(previous)}, latest={len(current)}, new identities={dict(added)}, "
                             f"removed identities={dict(missing)}, modified rows={dict(modified)}, "
                             f"changed fields={dict(fields)}, changed document fields={changed_top}. "
                             "Build again using the verified latest snapshot.")
    return {"rows":len(current),"snapshotSha256":digest,
            "bySource":dict(collections.Counter(s for s,i in current))}

class Tests(unittest.TestCase):
    def test_current_and_stale(self):
        def data(ids):
            return gzip.compress(json.dumps({"items":[{"source":"shmil","id":i} for i in ids]}).encode(),mtime=0)
        a,b=data(["1"]),data(["1","2"])
        r={"snapshotSha256":hashlib.sha256(b).hexdigest(),"rows":2}
        self.assertEqual(verify(b,b,r)["rows"],2)
        with self.assertRaisesRegex(ValueError,"STALE_CATALOG"):verify(a,b,r)
        with self.assertRaisesRegex(ValueError,"provenance"):verify(b,b,dict(r,snapshotSha256="bad"))
        with self.assertRaisesRegex(ValueError,"row count"):verify(b,b,dict(r,rows=3))

    def test_encoding_only_vs_real_metadata_change(self):
        doc={"items":[{"source":"bot","id":"1","durationMs":0}]}
        a=gzip.compress(json.dumps(doc).encode(),mtime=0)
        b=gzip.compress(json.dumps(doc,indent=2,sort_keys=True).encode(),mtime=123)
        report=lambda raw:{"snapshotSha256":hashlib.sha256(raw).hexdigest(),"rows":1}
        self.assertEqual(verify(a,b,report(b))["rows"],1)
        doc["items"][0]["durationMs"]=123000
        c=gzip.compress(json.dumps(doc).encode(),mtime=0)
        with self.assertRaisesRegex(ValueError,"STALE_CATALOG:.*modified rows=.*durationMs"):
            verify(a,c,report(c))
        doc["items"][0]["durationMs"]=0
        doc["weeklyAudit"]={"bot":"changed"}
        d=gzip.compress(json.dumps(doc).encode(),mtime=0)
        with self.assertRaisesRegex(ValueError,"STALE_CATALOG:.*weeklyAudit"):
            verify(a,d,report(d))

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--built",type=pathlib.Path)
    p.add_argument("--latest",type=pathlib.Path)
    p.add_argument("--report",type=pathlib.Path)
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["verify-catalog-publication"])
    else:
        try:print(json.dumps(verify(a.built.read_bytes(),a.latest.read_bytes(),json.loads(a.report.read_text())),sort_keys=True))
        except ValueError as exc:
            print("::error::"+str(exc),file=sys.stderr);raise SystemExit(1)
