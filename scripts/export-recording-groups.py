"""Extract stable, evidence-bound recording memberships from a released database."""
import collections
import hashlib
import json
import pathlib
import re
import sqlite3
import subprocess
import sys
import tempfile
import zipfile


def groups(database):
    rows = collections.defaultdict(list)
    with sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True) as db:
        for group, stamp in db.execute("SELECT smart_group,stamp FROM catalog_duplicate_index"):
            basis = stamp.rsplit(":", 1)[1]
            if not re.fullmatch(r"[A-Za-z0-9_-]{22}", basis):
                raise ValueError("Unrecognized recording stamp")
            rows[group].append(basis)
    result = sorted(" ".join(sorted(values)) for values in rows.values() if len(values) > 1)
    if not result:
        raise ValueError("Missing recording groups")
    return result


def latest(directory):
    # Previews are prereleases, so GitHub's releases/latest endpoint omits them.
    repo = "avraham-avinu-art/Music-Updater"
    releases = json.loads(subprocess.check_output(
        ["gh", "api", f"repos/{repo}/releases?per_page=100"]))
    candidates = [r for r in releases if not r["draft"] and
                  re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-native-preview)?", r["tag_name"])]
    release = max(candidates, key=lambda r: r["published_at"])
    tag = release["tag_name"]
    name = f"Music-Updater-{tag[1:]}.apk"
    asset, = [a for a in release["assets"] if a["name"] == name]
    apk = directory / name
    subprocess.run(["gh", "release", "download", tag, "--repo", repo,
                    "--pattern", name, "--output", str(apk)], check=True)
    digest = "sha256:" + hashlib.sha256(apk.read_bytes()).hexdigest()
    if digest != asset["digest"]:
        raise ValueError("Previous release asset digest mismatch")
    print(f"Recording baseline {tag} {digest}", file=sys.stderr)
    with zipfile.ZipFile(apk) as archive:
        path = archive.extract("assets/catalog-ready-20261203.db", directory)
    return pathlib.Path(path)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        source = latest(pathlib.Path(tmp)) if sys.argv[1] == "--latest" else pathlib.Path(sys.argv[1])
        print(*groups(source), sep="\n")
