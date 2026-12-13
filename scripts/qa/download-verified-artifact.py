#!/usr/bin/env python3
"""Download a specific Actions artifact, retry only transport/integrity failures,
and verify the service digest before atomically exposing any extracted files."""
import argparse
import hashlib
import json
import os
import pathlib
import re
import shutil
import stat
import subprocess
import tempfile
import time
import unittest
import zipfile

MAX_ARCHIVE = 512 * 1024 * 1024
MAX_EXPANDED = 1024 * 1024 * 1024
MAX_FILES = 4096

def sha(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()

def unpack(archive, digest, destination):
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        raise ValueError("Missing or invalid artifact digest")
    if archive.stat().st_size > MAX_ARCHIVE or "sha256:" + sha(archive) != digest:
        raise ValueError("Artifact archive checksum mismatch")
    with zipfile.ZipFile(archive) as z:
        infos = z.infolist()
        if len(infos) > MAX_FILES or sum(i.file_size for i in infos) > MAX_EXPANDED:
            raise ValueError("Artifact exceeds extraction limits")
        seen = set()
        for i in infos:
            p = pathlib.PurePosixPath(i.filename)
            if (p.is_absolute() or ".." in p.parts or "\\" in i.filename
                    or str(p) in seen or stat.S_ISLNK(i.external_attr >> 16)):
                raise ValueError("Unsafe artifact entry")
            seen.add(str(p))
        invalid = z.testzip()
        if invalid:
            raise ValueError("Artifact CRC mismatch")
        z.extractall(destination)

def verify_candidate(folder, source):
    if not re.fullmatch(r"[0-9a-f]{40}", source):
        raise ValueError("Invalid expected source commit")
    actual = (folder / "commit.txt").read_text().strip()
    if actual != source:
        raise ValueError("Artifact source commit mismatch")
    checked = set()
    for line in (folder / "sha256.txt").read_text().splitlines():
        m = re.fullmatch(r"([a-f0-9]{64}) [ *]deliver/([A-Za-z0-9._-]+)", line)
        if not m or m[2] in checked:
            raise ValueError("Invalid artifact manifest")
        p = folder / m[2]
        if not p.is_file() or sha(p) != m[1]:
            raise ValueError("Artifact member checksum mismatch: " + m[2])
        checked.add(m[2])
    required = {"native-debug.apk", "native-tests.apk",
                "Music-Updater-native-preview.apk", "catalog-coverage.json"}
    if not required <= checked:
        raise ValueError("Incomplete artifact manifest")
    for name in required:
        if name.endswith(".apk"):
            with zipfile.ZipFile(folder / name) as apk:
                if "AndroidManifest.xml" not in apk.namelist():
                    raise ValueError("Invalid APK: " + name)
    print("Verified candidate source " + actual)

def api_json(path):
    return json.loads(subprocess.check_output(["gh", "api", path], timeout=60))

def download(repo, run, name, destination, source):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo):
        raise ValueError("Invalid repository")
    if not re.fullmatch(r"[0-9]+", run) or not re.fullmatch(r"[A-Za-z0-9_.-]+", name):
        raise ValueError("Invalid run or artifact name")
    if destination.exists():
        raise ValueError("Artifact destination already exists")
    if source:
        run_info = api_json(f"repos/{repo}/actions/runs/{run}")
        if run_info.get("head_sha") != source:
            raise ValueError("Requested run does not match expected source")
    rows = api_json(f"repos/{repo}/actions/runs/{run}/artifacts?name={name}&per_page=100")["artifacts"]
    rows = [x for x in rows if x["name"] == name and not x["expired"]]
    if len(rows) != 1:
        raise ValueError("Expected exactly one unexpired named artifact")
    record = rows[0]
    artifact_id = str(record["id"])
    if not re.fullmatch(r"[0-9]+", artifact_id):
        raise ValueError("Invalid artifact ID")
    if int(record["size_in_bytes"]) > MAX_ARCHIVE:
        raise ValueError("Artifact exceeds download limit")
    digest = record.get("digest", "")
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        raise ValueError("Artifact has no verified service digest")
    destination.parent.mkdir(parents=True, exist_ok=True)
    for attempt in range(1, 4):
        try:
            with tempfile.TemporaryDirectory(prefix=".verified-artifact-", dir=destination.parent) as tmp:
                root = pathlib.Path(tmp)
                archive = root / "payload.zip"
                with archive.open("wb") as out:
                    subprocess.run(["gh", "api", f"repos/{repo}/actions/artifacts/{artifact_id}/zip"],
                                   stdout=out, check=True, timeout=150)
                if archive.stat().st_size != int(record["size_in_bytes"]):
                    raise ValueError("Downloaded artifact length mismatch")
                ready = root / "ready"
                ready.mkdir()
                unpack(archive, digest, ready)
                if source:
                    verify_candidate(ready, source)
                ready.rename(destination)
                print(f"Verified artifact {artifact_id} ({name}), attempt {attempt}")
                return
        except (OSError, subprocess.SubprocessError, zipfile.BadZipFile, ValueError) as exc:
            print(f"Artifact attempt {attempt}/3 failed: {type(exc).__name__}: {exc}", flush=True)
            if attempt == 3:
                raise
            time.sleep(attempt * 5)

class Tests(unittest.TestCase):
    def test_digest_and_crc(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            z = root / "artifact.zip"
            with zipfile.ZipFile(z, "w") as out:
                out.writestr("commit.txt", "test")
            digest = "sha256:" + sha(z)
            ready = root / "ready"
            ready.mkdir()
            unpack(z, digest, ready)
            self.assertEqual((ready / "commit.txt").read_text(), "test")
            with z.open("ab") as f:
                f.write(b"corrupt")
            with self.assertRaisesRegex(ValueError, "checksum"):
                unpack(z, digest, ready)

    def test_path_traversal(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            z = root / "artifact.zip"
            with zipfile.ZipFile(z, "w") as out:
                out.writestr("../escape", "bad")
            with self.assertRaisesRegex(ValueError, "Unsafe"):
                unpack(z, "sha256:" + sha(z), root / "ready")
            self.assertFalse((root / "escape").exists())

    def test_candidate_manifest(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            commit = "a" * 40
            (root / "commit.txt").write_text(commit)
            names = ["native-debug.apk", "native-tests.apk", "Music-Updater-native-preview.apk"]
            for name in names:
                with zipfile.ZipFile(root / name, "w") as z:
                    z.writestr("AndroidManifest.xml", "fixture")
            names += ["catalog-coverage.json"]
            (root / names[-1]).write_text("{}")
            (root / "sha256.txt").write_text("".join(sha(root / name) + "  deliver/" + name + "\n" for name in names))
            verify_candidate(root, commit)
            with self.assertRaisesRegex(ValueError, "source commit"):
                verify_candidate(root, "b" * 40)
            (root / names[0]).write_text("bad")
            with self.assertRaisesRegex(ValueError, "member checksum"):
                verify_candidate(root, commit)

if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--run", default=os.environ.get("GITHUB_RUN_ID", ""))
    p.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", ""))
    p.add_argument("--name")
    p.add_argument("--destination", type=pathlib.Path)
    p.add_argument("--source", default="")
    a = p.parse_args()
    if a.self_test:
        unittest.main(argv=["download-verified-artifact"])
    else:
        if not a.name or not a.destination:
            p.error("name and destination required")
        download(a.repository, a.run, a.name, a.destination, a.source)
