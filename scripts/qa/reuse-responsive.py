#!/usr/bin/env python3
"""Reuse only dark responsive tests with matching source, harness, built
payload and catalog inputs. All other device suites still execute on each APK.
A missing/expired/invalid proof causes fresh tests, not a skipped check.
"""
import argparse
import datetime
import hashlib
import json
import os
import pathlib
import re
import runpy
import subprocess
import tempfile
import unittest
import zipfile

ROOT=pathlib.Path(__file__).resolve().parents[2]
ARTIFACT="native-responsive-inputs-v1"
POLICY="dark-responsive-v1"
APK_NAMES=("native-debug.apk","native-tests.apk","Music-Updater-native-preview.apk")
# Only these known per-build, disposable values are not UI inputs. The fresh
# online and upgrade suites still exercise the generated TLS and archive time.
FIXTURE={"assets/update-fixture/ca.pem","assets/update-fixture/server.pem",
         "assets/update-fixture/server-key.pem"}
SIGNATURE=re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC))$",re.I)
HEX=re.compile(r"[0-9a-f]{64}")
RUN=re.compile(r"[0-9]+")

def add(h,name,data):
    raw=name.encode("utf-8")
    h.update(len(raw).to_bytes(8,"big"));h.update(raw)
    h.update(len(data).to_bytes(8,"big"));h.update(data)

def apk_digest(path):
    h=hashlib.sha256()
    with zipfile.ZipFile(path) as z:
        names=z.namelist()
        if len(set(names))!=len(names):raise ValueError("Duplicate APK entry")
        for name in sorted(names):
            if name.endswith("/") or SIGNATURE.fullmatch(name):continue
            if name=="assets/catalog-built-at.txt":continue
            if path.name=="native-tests.apk" and name in FIXTURE:continue
            add(h,name,z.read(name))
    return h.hexdigest()

def fingerprint(folder):
    h=hashlib.sha256()
    # Deliberately include the whole app, scripts and build/toolchain inputs.
    # No fragile guesses about indirect Java/resource dependencies.
    tree=subprocess.check_output(["git","ls-tree","-r","HEAD","--","app","scripts",
        "gradle","catalog-seed","build.gradle","settings.gradle","gradle.properties",
        "gradlew","gradlew.bat",".github/workflows/native-runtime.yml"],cwd=ROOT)
    add(h,"tracked-inputs",tree)
    add(h,"runner",("\n".join(os.environ.get(k,"") for k in ("ImageOS","ImageVersion","RUNNER_ARCH"))).encode())
    add(h,"java",subprocess.check_output(["java","-version"],stderr=subprocess.STDOUT))
    # Calendar fixtures depend on the current date: don't reuse across days.
    add(h,"calendar-day",datetime.datetime.now(datetime.timezone.utc).date().isoformat().encode())
    for name in APK_NAMES:
        add(h,name,apk_digest(folder/name).encode())
    for path in sorted((folder/"catalog-inputs").glob("*.json.gz")):
        add(h,path.name,path.read_bytes())
    return h.hexdigest()

def api(path):
    return json.loads(subprocess.check_output(["gh","api",path],timeout=12))

def read_manifest(path):
    data=json.loads(path.read_text())
    if not isinstance(data,dict) or data.get("policy")!=POLICY or not HEX.fullmatch(str(data.get("fingerprint",""))):
        raise ValueError("Invalid QA input proof")
    if not RUN.fullmatch(str(data.get("run",""))) or not re.fullmatch(r"[0-9a-f]{40}",str(data.get("source",""))):
        raise ValueError("Invalid QA provenance")
    if data.get("reuse_run")!="" and not RUN.fullmatch(str(data.get("reuse_run",""))):
        raise ValueError("Invalid QA reuse source")
    return data

def fresh_proof(repo,run,expected):
    if not RUN.fullmatch(run) or run==expected["run"]:raise ValueError("Invalid prior run")
    info=api(f"repos/{repo}/actions/runs/{run}")
    if (info.get("conclusion")!="success" or info.get("status")!="completed"
            or info.get("head_repository",{}).get("full_name")!=repo
            or info.get("path","").split("@")[0]!=".github/workflows/native-runtime.yml"):
        raise ValueError("Prior run is not a successful native build in this repository")
    rows=api(f"repos/{repo}/actions/runs/{run}/artifacts?name={ARTIFACT}&per_page=100")["artifacts"]
    rows=[x for x in rows if x.get("name")==ARTIFACT and not x.get("expired")]
    if len(rows)!=1 or not 0<int(rows[0].get("size_in_bytes",0))<=65536:
        raise ValueError("Missing or invalid small QA evidence artifact")
    record=rows[0]
    artifact_id=str(record["id"])
    if not RUN.fullmatch(artifact_id):raise ValueError("Invalid artifact ID")
    downloader=runpy.run_path(str(ROOT/"scripts/qa/download-verified-artifact.py"))
    # One short attempt only. A slow, missing or expired optional artifact
    # must not turn a performance optimisation into another long queue.
    with tempfile.TemporaryDirectory() as tmp:
        root=pathlib.Path(tmp);archive=root/"proof.zip";dest=root/"proof";dest.mkdir()
        with archive.open("wb") as out:
            subprocess.run(["gh","api",f"repos/{repo}/actions/artifacts/{artifact_id}/zip"],
                           stdout=out,check=True,timeout=12)
        if archive.stat().st_size!=int(record["size_in_bytes"]):
            raise ValueError("QA proof artifact length mismatch")
        downloader["unpack"](archive,record.get("digest",""),dest)
        prior=read_manifest(dest/"qa-responsive.json")
    if (prior["run"]!=run or prior["source"]!=info["head_sha"]
            or prior["reuse_run"]!="" or prior["fingerprint"]!=expected["fingerprint"]):
        raise ValueError("No independently executed identical responsive QA evidence")
    jobs=api(f"repos/{repo}/actions/runs/{run}/jobs?per_page=100")["jobs"]
    gate=runpy.run_path(str(ROOT/"scripts/verify-native-qa-gate.py"))
    if gate["verify"](jobs)!=len(gate["DARK_REQUIRED"]):
        raise ValueError("Prior run is not the dark-only QA matrix")
    # Independently verify that the earlier emulator steps really ran.
    responsive=[j for j in jobs if j["name"].startswith(("responsive-established (","responsive-extended ("))]
    if len(responsive)!=14 or any(not any(
            step.get("name")=="Run reactivecircus/android-emulator-runner@v2" and step.get("conclusion")=="success"
            for step in j.get("steps",[])) for j in responsive):
        raise ValueError("Earlier responsive matrix was not actually executed")
    return True

def plan():
    repo=os.environ["GITHUB_REPOSITORY"]
    folder=pathlib.Path("deliver")
    data={"policy":POLICY,"run":os.environ["GITHUB_RUN_ID"],
          "source":os.environ["GITHUB_SHA"],"fingerprint":fingerprint(folder),"reuse_run":""}
    # Optional optimisation, bounded search; a provider or cache failure
    # must never make a build pass without running the tests.
    try:
        runs=api(f"repos/{repo}/actions/workflows/native-runtime.yml/runs?status=success&per_page=4")["workflow_runs"]
        for row in runs:
            run=str(row["id"])
            if run==data["run"]:continue
            try:
                if fresh_proof(repo,run,data):
                    data["reuse_run"]=run
                    break
            except (OSError,ValueError,KeyError,TypeError,AttributeError,subprocess.SubprocessError,zipfile.BadZipFile):
                continue
    except (OSError,ValueError,KeyError,TypeError,AttributeError,subprocess.SubprocessError):
        print("Prior QA evidence unavailable; all responsive tests will run.")
    (folder/"qa-responsive.json").write_text(json.dumps(data,sort_keys=True)+"\n")
    with open(os.environ["GITHUB_OUTPUT"],"a") as out:
        out.write("reuse_run="+data["reuse_run"]+"\n")
    print("Responsive QA:", "verified identical prior run "+data["reuse_run"] if data["reuse_run"] else "fresh dark matrix required")

def validate(path):
    data=read_manifest(path)
    if data["run"]!=os.environ["SOURCE_RUN"] or data["source"]!=os.environ["SOURCE_SHA"]:
        raise ValueError("Responsive input proof belongs to another build")
    repo=os.environ["GITHUB_REPOSITORY"]
    jobs=api(f"repos/{repo}/actions/runs/{data['run']}/jobs?per_page=100")["jobs"]
    responsive=[j for j in jobs if j["name"].startswith(("responsive-established (","responsive-extended ("))]
    if len(responsive)!=14:raise ValueError("Incomplete current responsive matrix")
    if data["reuse_run"]:
        if any(not any(step.get("name")=="Reuse previously successful identical responsive inputs"
                and step.get("conclusion")=="success" for step in j.get("steps",[])) for j in responsive):
            raise ValueError("Current responsive reuse record missing")
        fresh_proof(repo,data["reuse_run"],data)
    elif any(not any(step.get("name")=="Run reactivecircus/android-emulator-runner@v2"
                and step.get("conclusion")=="success" for step in j.get("steps",[])) for j in responsive):
        raise ValueError("Fresh responsive test execution missing")
    print("Responsive QA evidence verified:",data["reuse_run"] or "fresh run")

class Tests(unittest.TestCase):
    def test_payload(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=pathlib.Path(tmp)/"native-tests.apk"
            def write(timestamp,fixture,code):
                with zipfile.ZipFile(p,"w") as z:
                    z.writestr("AndroidManifest.xml","manifest")
                    z.writestr("classes.dex",code)
                    z.writestr("META-INF/TEST.RSA",timestamp)
                    z.writestr("assets/catalog-built-at.txt",timestamp)
                    z.writestr("assets/update-fixture/server.pem",fixture)
            write("1","a","original");base=apk_digest(p)
            write("2","b","original");self.assertEqual(base,apk_digest(p))
            write("2","b","changed");self.assertNotEqual(base,apk_digest(p))
    def test_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=pathlib.Path(tmp)/"qa-responsive.json"
            data={"policy":POLICY,"run":"123","source":"a"*40,"fingerprint":"b"*64,"reuse_run":""}
            p.write_text(json.dumps(data));self.assertEqual(read_manifest(p),data)
            data["fingerprint"]="bad";p.write_text(json.dumps(data))
            with self.assertRaises(ValueError):read_manifest(p)
if __name__=="__main__":
    parser=argparse.ArgumentParser()
    group=parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--plan",action="store_true")
    group.add_argument("--validate",type=pathlib.Path)
    group.add_argument("--self-test",action="store_true")
    args=parser.parse_args()
    if args.self_test:unittest.main(argv=[__file__])
    elif args.plan:plan()
    else:validate(args.validate)
