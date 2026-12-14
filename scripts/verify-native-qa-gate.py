#!/usr/bin/env python3
"""Fail closed on missing, extra, duplicate or unsuccessful native QA jobs.
Matrix display names may be truncated by the GitHub API; profile IDs are not.
"""
import collections,json,re,sys,unittest
FIXED={"build","pair","visual-reference","verify-wide"}
API={f"{kind} ({api})" for kind in ("verify","upgrade","pipeline") for api in (30,35)}
REGRESSION={f"regression ({api}, {kind})" for api in (30,35) for kind in ("archive","store","storage")}
VISUAL={f"visual-parity ({case})" for case in ("phone-dark","phone-dim","phone-light","wide-dark","tablet-light","narrow-stress","desktop-1366")}
RESPONSIVE={
    "responsive-established":{(29,"standard-dim"),(30,"small-large-text"),(32,"large-phone"),(33,"tablet-portrait"),(34,"wide-short"),(35,"standard-large-text"),(35,"large-tablet"),(30,"desktop-1366")},
    "responsive-extended":{(26,"small-low-density"),(30,"compact-480x640"),(27,"compact-portrait"),(28,"narrow-high-density"),(31,"standard-landscape"),(36,"modern-narrow")},
}
LEGACY_REQUIRED=FIXED|API|REGRESSION|VISUAL|{f"{kind} ({api}, {case})" for kind,profiles in RESPONSIVE.items() for api,case in profiles}
# The new policy keeps every Android/viewport profile, but uses the dark
# theme exclusively. The expensive 1.0.38 audit is a manual workflow.
DARK_REQUIRED=(LEGACY_REQUIRED-VISUAL-{"visual-reference","responsive-established (29, standard-dim)"})|{"responsive-established (29, standard-phone)"}
GESHER_REQUIRED={'live-source','gesher-prepare','merge-verified'}|{f'gesher ({mode})' for mode in ('screens','scroll','interactive','appearance','upgrade','download','memory')}
GESHER_OPTIONAL=GESHER_REQUIRED|{'gesher'}
REQUIRED=DARK_REQUIRED
PATTERN=re.compile(r"^(responsive-established|responsive-extended) \((\d+), [^,]+, ([a-z0-9-]+), ")
def canonical(name):
    match=PATTERN.match(name)
    if match:return f"{match[1]} ({match[2]}, {match[3]})"
    return name
def verify(jobs):
    seen=collections.Counter()
    failed=[]
    optional=[j for j in jobs if canonical(j["name"]) in GESHER_OPTIONAL]
    active=any(j.get("conclusion")!="skipped" for j in optional)
    for job in jobs:
        name=job["name"]
        if name in ("publish-preview","publish-preview / publish"):continue
        key=canonical(name)
        if key in GESHER_OPTIONAL and not active and job.get("conclusion")=="skipped":continue
        seen[key]+=1
        if job.get("conclusion")!="success":failed.append(key)
    # Old immutable releases remain verifiable against their original full
    # matrix; a partial legacy run must never qualify as the new policy.
    required=DARK_REQUIRED if "responsive-established (29, standard-phone)" in seen else LEGACY_REQUIRED
    if active:required=required|GESHER_REQUIRED
    missing=sorted(required-set(seen))
    extra=sorted(set(seen)-required)
    duplicate=sorted(k for k,v in seen.items() if v!=1)
    if missing or extra or duplicate or failed:
        raise ValueError(f"QA gate: missing={missing}; extra={extra}; duplicate={duplicate}; failed={failed}")
    return len(seen)

class Tests(unittest.TestCase):
    def sample(self,required=REQUIRED):
        jobs=[]
        for key in sorted(required):
            name=key
            if key.startswith("responsive-"):
                prefix,rest=key.split(" (")
                api,case=rest[:-1].split(", ")
                name=f"{prefix} ({api}, google_apis, {case}, 1366x728, ..."
            jobs.append({"name":name,"conclusion":"success"})
        return jobs
    def test_exact_matrix(self):
        jobs=self.sample()
        self.assertEqual(verify(jobs),29)
        self.assertEqual(verify(jobs+[{"name":"publish-preview / publish","conclusion":None}]),29)
        self.assertEqual(verify(self.sample(LEGACY_REQUIRED)),37)
        self.assertEqual(verify(jobs+self.sample(GESHER_REQUIRED)),39)
        self.assertEqual(verify(jobs+[{"name":key,"conclusion":"skipped"} for key in GESHER_REQUIRED]),29)
        self.assertEqual(verify(jobs+[{"name":key,"conclusion":"skipped"} for key in ("live-source","gesher-prepare","gesher","merge-verified")]),29)
        with self.assertRaisesRegex(ValueError,"missing="):verify(jobs+[{"name":"gesher-prepare","conclusion":"success"}])
        with self.assertRaisesRegex(ValueError,"missing="):
            verify([j for j in self.sample(LEGACY_REQUIRED) if not j["name"].startswith("visual")])
        with self.assertRaisesRegex(ValueError,"extra="):
            verify(jobs+[{"name":"visual-reference","conclusion":"success"}])
        with self.assertRaisesRegex(ValueError,"missing="):verify(jobs[:-1])
        with self.assertRaisesRegex(ValueError,"duplicate="):verify(jobs+[jobs[0]])
        with self.assertRaisesRegex(ValueError,"extra="):verify(jobs+[{"name":"unrecognized","conclusion":"success"}])
        jobs[0]["conclusion"]="failure"
        with self.assertRaisesRegex(ValueError,"failed="):verify(jobs)
if __name__=="__main__":
    if sys.argv[1]=="--self-test":unittest.main(argv=[sys.argv[0]])
    else:
        print("Verified QA jobs:",verify(json.load(open(sys.argv[1],encoding="utf-8"))["jobs"]))
