#!/usr/bin/env python3
"""Install a validated latest public catalog without losing prior identities."""
import argparse,gzip,hashlib,json,pathlib,unittest
def ids(raw):
    rows=json.loads(gzip.decompress(raw))["items"]
    result=set()
    for row in rows:
        k=(row["source"],row["id"])
        if k[0] not in ("news","nigun","shmil","bot") or not k[1] or not row.get("url") or k in result:raise ValueError("Invalid catalog identity")
        result.add(k)
    return result
def validate(old,new,report):
    if hashlib.sha256(new).hexdigest()!=report["snapshotSha256"]:raise ValueError("Catalog digest mismatch")
    before,after=ids(old),ids(new)
    if before-after or len(after)!=report["rows"]:raise ValueError("Catalog coverage mismatch")
    return len(after-before)
class Tests(unittest.TestCase):
    def test_preserve_and_add(self):
        def data(names):
            return gzip.compress(json.dumps({"items":[{"source":"bot","id":n,"url":"https://example.invalid/"+n} for n in names]}).encode())
        old,new=data(["a"]),data(["a","b"])
        report={"snapshotSha256":hashlib.sha256(new).hexdigest(),"rows":2}
        self.assertEqual(validate(old,new,report),1)
        with self.assertRaises(ValueError):validate(data(["c"]),new,report)
        with self.assertRaises(ValueError):validate(old,new,dict(report,rows=3))
        with self.assertRaises(ValueError):validate(old,new,dict(report,snapshotSha256="bad"))
if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--self-test",action="store_true")
    p.add_argument("--latest",type=pathlib.Path)
    p.add_argument("--report",type=pathlib.Path)
    p.add_argument("--seed",type=pathlib.Path,default=pathlib.Path("catalog-seed/verified-live.json.gz"))
    a=p.parse_args()
    if a.self_test:unittest.main(argv=["load-latest-catalog"])
    else:
        raw=a.latest.read_bytes()
        added=validate(a.seed.read_bytes(),raw,json.loads(a.report.read_text()))
        temp=a.seed.with_suffix(".incoming")
        temp.write_bytes(raw);temp.replace(a.seed)
        print("VERIFIED_NEW_CATALOG_IDENTITIES",added)
