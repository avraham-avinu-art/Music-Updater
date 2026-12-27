#!/usr/bin/env python3
"""Verify an already published immutable version before skipping repeat signing.

A branch promotion/retry may rebuild the same commit with a newer scan input.
Never replace the published APK. A new version is required for newer inputs.
"""
import hashlib
import json
import os
import pathlib
import re
import runpy
import subprocess
import tempfile

SIGN = runpy.run_path(str(pathlib.Path(__file__).with_name("sign-permanent-preview.py")))
REPO = os.environ["GITHUB_REPOSITORY"]
SHA = os.environ["SOURCE_SHA"]
SDK = pathlib.Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
GATE = re.compile(r"^(?:verify|upgrade|regression|responsive-established|responsive-extended|pipeline|visual-parity) \(")

def api(path, optional=False):
    p = subprocess.run(["gh", "api", "repos/"+REPO+"/"+path], text=True, capture_output=True)
    if p.returncode:
        if optional and "HTTP 404" in p.stderr:
            return None
        raise RuntimeError("Could not inspect " + path)
    return json.loads(p.stdout)

def require(value, message):
    if not value:
        raise ValueError(message)

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def main():
    require(re.fullmatch(r"[a-f0-9]{40}", SHA), "Invalid source commit")
    candidate = pathlib.Path("deliver/Music-Updater-native-preview.apk")
    identity = SIGN["identity"](str(SDK/"aapt"), candidate)
    version = identity[2]
    expected = os.environ.get("EXPECTED_VERSION", "")
    require(not expected or version == expected, "Unexpected candidate version")
    tag = "v"+version
    tagged = api("git/ref/tags/"+tag, optional=True)
    if tagged is not None:
        require(tagged["object"]["sha"] == SHA and tagged["object"]["type"] == "commit",
                "Existing tag refers to another commit; increment version")
    release = api("releases/tags/"+tag, optional=True)
    if not release or release["draft"]:
        return
    require(tagged is not None and release["prerelease"], "Existing published release is not the expected preview")
    body = release.get("body") or ""
    require("Source commit: "+SHA in body.splitlines(), "Existing release has wrong source provenance")
    match = re.search(r"(?m)^Build and tests: https://github\.com/"+re.escape(REPO)+r"/actions/runs/(\d+)$", body)
    require(match, "Missing original CI evidence")
    run = match.group(1)
    info = api("actions/runs/"+run)
    require(info["head_sha"]==SHA and info["conclusion"]=="success", "Original release run did not pass")
    jobs = api("actions/runs/"+run+"/jobs?per_page=100")["jobs"]
    qa = [j for j in jobs if j["name"] in {"build","pair","visual-reference"} or GATE.search(j["name"])]
    # The existing immutable artifact must pass the exact current matrix.
    # Earlier releases are not silently reclassified as current QA evidence.
    gate=runpy.run_path(str(pathlib.Path(__file__).with_name("verify-native-qa-gate.py")))["verify"]
    gate(jobs)
    require(any(j["name"]=="publish-preview / publish" and j["conclusion"]=="success" for j in jobs),
            "Original publication was not verified")
    filename = "Music-Updater-"+version+".apk"
    personal="Music-Updater-Personal-"+version+".apk"
    dual = pathlib.Path("deliver/personal-release.apk").is_file()
    names = {filename,"SHA256SUMS.txt","signing-verification.txt"}
    if dual: names.add(personal)
    has_coverage = "APK coverage report: catalog-coverage.json" in body.splitlines()
    if has_coverage:
        names.add("catalog-coverage.json")
    assets = {a["name"]:a for a in release["assets"]}
    require(names.issubset(assets), "Missing published assets")
    with tempfile.TemporaryDirectory(prefix="existing-release-") as td:
        root = pathlib.Path(td)
        for name in sorted(names):
            subprocess.run(["gh","release","download",tag,"--repo",REPO,"--pattern",name,"--dir",td],check=True)
            require(assets[name].get("digest")=="sha256:"+digest(root/name), "Published asset digest mismatch: "+name)
        checksum = (root/"SHA256SUMS.txt").read_text(encoding="ascii").splitlines()
        require(checksum == [digest(root/filename)+"  "+filename]+([digest(root/personal)+"  "+personal] if dual else []), "Published APK checksum mismatch")
        require(SIGN["identity"](str(SDK/"aapt"),root/filename)==identity, "Published APK identity mismatch")
        SIGN["verify"](str(SDK/"apksigner"),root/filename)
        if dual:
            personal_id=SIGN["identity"](str(SDK/"aapt"),root/personal,identity[0]+".personal")
            require(personal_id[1:]==identity[1:], "Personal edition version mismatch")
            SIGN["verify"](str(SDK/"apksigner"),root/personal)
            require(SIGN["payload"](root/personal)==SIGN["payload"](pathlib.Path("deliver/personal-release.apk")), "Personal edition payload mismatch")
        if has_coverage:
            report_path = root/"catalog-coverage.json"
            require("APK coverage SHA-256: "+digest(report_path) in body.splitlines(), "Coverage report digest mismatch")
            coverage = json.loads(report_path.read_text())
            audit = runpy.run_path(str(pathlib.Path(__file__).with_name("release-catalog-coverage.py")))["audit"]
            require(audit(root/filename, coverage["buildAudit"]) == coverage, "Published coverage differs from signed APK")
        same_payload = SIGN["payload"](root/filename)==SIGN["payload"](candidate)
    message = "Reused original fully verified release "+tag+" from run "+run+"."
    if not same_payload:
        message += " Current rebuild has different inputs; published bytes were preserved. Increment the version to distribute new inputs."
    print(message, flush=True)
    with open(os.environ["GITHUB_OUTPUT"],"a") as f:
        f.write("reused=true\n")
    with open(os.environ["GITHUB_STEP_SUMMARY"],"a") as f:
        f.write(message+"\n")

if __name__ == "__main__":
    main()
