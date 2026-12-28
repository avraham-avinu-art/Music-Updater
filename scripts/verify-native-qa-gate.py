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
GESHER_OPTIONAL=GESHER_REQUIRED|{'gesher','gesher-qa'}
# The performance release is a stricter matrix, never an exception to it.
PERFORMANCE_EXTRA={'performance-compare','bot-download','verification-gate'}
PERFORMANCE_REQUIRED=DARK_REQUIRED|GESHER_REQUIRED|PERFORMANCE_EXTRA
# Explicit owner-authorized external ShirBot deferral for 1.0.168 only.
# A failed/missing normal bot-download job still never passes the ordinary gate.
SHIRBOT_DEFERRED="shirbot-live-deferred-v168"
PERFORMANCE_DEFERRED_REQUIRED=(PERFORMANCE_REQUIRED-{"bot-download"})|{SHIRBOT_DEFERRED}
REQUIRED=DARK_REQUIRED
PATTERN=re.compile(r"^(responsive-established|responsive-extended) \((\d+), [^,]+, ([a-z0-9-]+), ")
def canonical(name):
    match=PATTERN.match(name)
    if match:return f"{match[1]} ({match[2]}, {match[3]})"
    return name
def verify(jobs,before_performance_merge=False,shirbot_deferred=False):
    performance=before_performance_merge or any(canonical(j["name"]) in PERFORMANCE_EXTRA|{SHIRBOT_DEFERRED} for j in jobs)
    if shirbot_deferred and not performance:
        raise ValueError("ShirBot deferral requires the exact performance matrix")
    seen=collections.Counter()
    failed=[]
    optional=[j for j in jobs if canonical(j["name"]) in GESHER_OPTIONAL]
    active=any(j.get("conclusion")!="skipped" for j in optional)
    for job in jobs:
        name=job["name"]
        if name in ("publish-preview","publish-preview / publish"):continue
        if name=="verify-desktop" and job.get("conclusion")=="skipped":continue
        key=canonical(name)
        if before_performance_merge and key=="merge-verified":
            if job.get("conclusion") not in (None,"success"):failed.append(key)
            continue
        if key in GESHER_OPTIONAL and not active and job.get("conclusion")=="skipped":continue
        seen[key]+=1
        if job.get("conclusion")!="success":failed.append(key)
    # Old immutable releases remain verifiable against their original full
    # matrix; a partial legacy run must never qualify as the new policy.
    required=DARK_REQUIRED if "responsive-established (29, standard-phone)" in seen else LEGACY_REQUIRED
    if "verify-desktop / desktop" in seen:required=required|{"verify-desktop / desktop"}
    if active:required=required|GESHER_REQUIRED
    if performance:
        required=(PERFORMANCE_DEFERRED_REQUIRED if shirbot_deferred else PERFORMANCE_REQUIRED)-({"merge-verified"} if before_performance_merge else set())
    missing=sorted(required-set(seen))
    extra=sorted(set(seen)-required)
    duplicate=sorted(k for k,v in seen.items() if v!=1)
    if missing or extra or duplicate or failed:
        raise ValueError(f"QA gate: missing={missing}; extra={extra}; duplicate={duplicate}; failed={failed}")
    return len(seen)

class Tests(unittest.TestCase):
    def test_desktop_verification(self):
        jobs=self.sample()
        desktop={"name":"verify-desktop / desktop","conclusion":"success"}
        self.assertEqual(verify(jobs+[{"name":"verify-desktop","conclusion":"skipped"}]),len(jobs))
        self.assertEqual(verify(jobs+[desktop]),len(jobs)+1)
        for bad in ["failure","cancelled",None]:
            with self.assertRaises(ValueError):verify(jobs+[dict(desktop,conclusion=bad)])
        with self.assertRaises(ValueError):verify(jobs+[desktop,desktop])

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
    def test_branch_only_gesher_placeholder(self):
        jobs=self.sample()+[dict(name="gesher-qa",conclusion="skipped")]
        self.assertEqual(verify(jobs),len(REQUIRED))
        for state in ("failure","cancelled",None,"success"):
            with self.assertRaises(ValueError):
                verify(self.sample()+[dict(name="gesher-qa",conclusion=state)])
        with self.assertRaises(ValueError):verify(jobs[:-2]+jobs[-1:])
    def test_performance_matrix(self):
        jobs=self.sample(PERFORMANCE_REQUIRED)
        self.assertEqual(verify(jobs),42)
        self.assertEqual(verify(jobs,True),41)
        running=[dict(j,conclusion=None) if j["name"]=="merge-verified" else j for j in jobs]
        self.assertEqual(verify(running,True),41)
        with self.assertRaisesRegex(ValueError,"failed="):verify(running)
        for omitted in ("performance-compare","bot-download","verification-gate","merge-verified","pipeline (35)","gesher (download)"):
            with self.assertRaisesRegex(ValueError,"missing="):verify([j for j in jobs if j["name"]!=omitted])
        for failed in PERFORMANCE_EXTRA:
            with self.assertRaisesRegex(ValueError,"failed="):verify([dict(j,conclusion="failure") if j["name"]==failed else j for j in jobs])
        with self.assertRaisesRegex(ValueError,"missing="):verify(self.sample(DARK_REQUIRED|GESHER_REQUIRED),True)
    def test_explicit_v168_shirbot_deferral(self):
        jobs=self.sample(PERFORMANCE_DEFERRED_REQUIRED)
        self.assertEqual(verify(jobs,False,True),42)
        self.assertEqual(verify(jobs,True,True),41)
        with self.assertRaisesRegex(ValueError,"missing="):verify(jobs)
        with self.assertRaisesRegex(ValueError,"missing="):verify(self.sample(PERFORMANCE_REQUIRED),False,True)
        with self.assertRaisesRegex(ValueError,"ShirBot deferral"):verify(self.sample(),False,True)
        for omitted in (SHIRBOT_DEFERRED,"performance-compare","verification-gate","merge-verified","pipeline (35)","gesher (download)","live-source"):
            with self.assertRaisesRegex(ValueError,"missing="):
                verify([j for j in jobs if j["name"]!=omitted],False,True)
            with self.assertRaisesRegex(ValueError,"failed="):
                verify([dict(j,conclusion="failure") if j["name"]==omitted else j for j in jobs],False,True)
        with self.assertRaisesRegex(ValueError,"extra="):verify(jobs+[{"name":"bot-download","conclusion":"failure"}],False,True)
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
        args=sys.argv[1:]
        before="--before-performance-merge" in args
        deferred="--shirbot-live-deferred-v168" in args
        positional=[a for a in args if a not in ("--before-performance-merge","--shirbot-live-deferred-v168")]
        if len(positional)!=1 or any(a.startswith("--") for a in positional):raise SystemExit("Invalid QA gate arguments")
        count=verify(json.load(open(positional[0],encoding="utf-8"))["jobs"],before,deferred)
        if deferred:print("External ShirBot live download: DEFERRED at owner's request for 1.0.168 only; not verified")
        print("Verified required QA jobs:",count)
