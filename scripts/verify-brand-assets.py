#!/usr/bin/env python3
"""Check approved pixels and the Android resource references that select them."""
import argparse
import hashlib
import io
import re
import subprocess
import zipfile
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[1] / "app/src/main"
# RGBA digests of the approved original artwork.
APPROVED = {
    "assets/brand-logo.png": (256, "2dedf0a87be2020216cb23620a05bb04d214e5a3435708db8a637d2b3bdc2010"),
    "res/drawable-nodpi/brand_icon.png": (512, "a841ae6467d2464012ca98a71def862cd258d8bdf13cce8718ef676e1ee98ce3"),
    "res/drawable-nodpi/launcher_foreground.png": (512, "024111283971481bdf47f442d960ff7f1929409682b65946f932fb611a3ad621"),
    "res/mipmap-mdpi/ic_launcher.png": (48, "aba06cc6e364d521ee5731432b874a2a5d0293b864efb2470050b5c2ceaff94d"),
    "res/mipmap-hdpi/ic_launcher.png": (72, "38ea5f7ac4a8ed8ab30cc3f3ba987c5fac22d16bce9cad524d21a629bc164283"),
    "res/mipmap-xhdpi/ic_launcher.png": (96, "4bef97c16fb133333c755cc6e4a1e003aed518fd487a232a9b15ff1157b67a67"),
    "res/mipmap-xxhdpi/ic_launcher.png": (144, "512e4f5bf8032a9aea6addecf039db8bbc5fa6a72a53e15e1264a5630697fe16"),
    "res/mipmap-xxxhdpi/ic_launcher.png": (192, "f079d8e65c47ac6f4319f7e08052190fa9dc1a63ccee84e036617109a8c6ae91"),
}

# Preserve the original source bytes, not merely identical decoded pixels.
# Prevent accidental metadata edits or replacement during a later re-export.
ORIGINAL_BLOBS = {
    "assets/brand-logo.png": "45c5bce5015a3dff17ec6e6faab7d967900c6390",
    "res/drawable-nodpi/brand_icon.png": "5768454c89d6e5f3e63d67c573a14a2102f5b325",
    "res/drawable-nodpi/launcher_foreground.png": "9179b2d43ff96f8bf25ad1f1cda1d498414c6c59",
    "res/mipmap-hdpi/ic_launcher.png": "5c961e0ad37a221fc2b94aae49e1ffda26595970",
    "res/mipmap-mdpi/ic_launcher.png": "d200c940232c594d6fc2c91911523ac5135e77b7",
    "res/mipmap-xhdpi/ic_launcher.png": "9a9054d6cce1ce22a5c0c417339ba742374df18d",
    "res/mipmap-xxhdpi/ic_launcher.png": "c63826e07ecbcd66bb4ec855dca0a8288c6b4fa9",
    "res/mipmap-xxxhdpi/ic_launcher.png": "ae4cc3e811500742f4a3781e91ed532688cd22b3",
}


def verify_original_source(name, data):
    blob = hashlib.sha1(b"blob " + str(len(data)).encode("ascii") + b"\0" + data).hexdigest()
    if blob != ORIGINAL_BLOBS[name]:
        raise ValueError(f"Original PNG source bytes changed: {name}")
    verify_art(name, pixels(data, name))


def pixels(data, name):
    with Image.open(io.BytesIO(data)) as image:
        if image.format != "PNG":
            raise ValueError(f"{name} is {image.format}, expected PNG")
        image.verify()
    with Image.open(io.BytesIO(data)) as image:
        return image.size, hashlib.sha256(image.convert("RGBA").tobytes()).hexdigest()


def verify_art(name, value):
    edge, digest = APPROVED[name]
    if value != ((edge, edge), digest):
        raise ValueError(f"Wrong artwork for {name}: {value}")


def resource_table(dump):
    ids, files = {}, {}
    current = None
    for line in dump.splitlines():
        header = re.match(r"\s*resource (0x[\da-fA-F]+) (?:[\w.]+:)?([\w]+/[\w.]+)", line)
        if header:
            resource_id, current = header.groups()
            ids[current] = resource_id
            files[current] = {}
        elif current:
            entry = re.match(r"\s*\(([^)]*)\) \(file\) (res/\S+)", line)
            if entry:
                config, path = entry.groups()
                files[current][config] = path
    return ids, files


def verify_apk(apk, aapt2):
    def dump(kind, *extra):
        return subprocess.check_output([aapt2, "dump", kind, str(apk), *extra], text=True)

    ids, files = resource_table(dump("resources"))
    def path_for(resource, density, suffix):
        matches = [p for config, p in files[resource].items()
                   if (density in config.split("-") if density else config == "") and p.endswith(suffix)]
        if len(matches) != 1:
            raise ValueError(f"Expected one {resource} ({density}) {suffix}, found {files[resource]}")
        return matches[0]

    def reference(xml, element, attribute, resource):
        active = False
        for line in dump("xmltree", "--file", xml).splitlines():
            tag = re.match(r"\s*E: ([^ (]+)", line)
            if tag:
                active = tag[1] == element
            if active and re.search(rf"\b{attribute}\([^)]*\)\s*=\s*@{ids[resource]}\b", line, re.I):
                return
        raise ValueError(f"{xml} {element}@{attribute} does not reference {resource}")

    with zipfile.ZipFile(apk) as archive:
        bad = archive.testzip()
        if bad is not None:
            raise ValueError(f"Corrupt APK entry {bad}")
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError("Duplicate ZIP entries in APK")
        images = {p: pixels(archive.read(p), p) for p in names if p.lower().endswith(".png")}
        for name in APPROVED:
            if name.startswith("assets/"):
                packaged = name
            else:
                _, folder, filename = name.split("/")
                kind, density = folder.split("-")
                packaged = path_for(kind + "/" + Path(filename).stem, density, ".png")
            verify_art(name, images[packaged])
            print(f"{name} -> {packaged}")
        launcher = "mipmap/ic_launcher"
        reference("AndroidManifest.xml", "application", "icon", launcher)
        reference("AndroidManifest.xml", "application", "roundIcon", launcher)
        adaptive = path_for(launcher, "anydpi", ".xml")
        if len(files[launcher]) != 6:
            raise ValueError(f"Unexpected launcher configurations: {files[launcher]}")
        reference(adaptive, "foreground", "drawable", "drawable/launcher_foreground")
        reference(adaptive, "background", "drawable", "drawable/launcher_background")
        reference(path_for("drawable/ic_launcher", "", ".xml"), "bitmap", "src", "drawable/brand_icon")
        print(f"Decoded {len(images)} PNGs and verified all eight resource mappings")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path, nargs="?")
    parser.add_argument("--aapt2", default="aapt2")
    args = parser.parse_args()
    if set(ORIGINAL_BLOBS) != set(APPROVED):
        raise ValueError("Original PNG inventory mismatch")
    actual = {p.relative_to(ROOT).as_posix() for p in ROOT.rglob("*.png")}
    if actual != set(APPROVED):
        raise ValueError(f"Unexpected PNG inventory: {sorted(actual ^ set(APPROVED))}")
    for name in APPROVED:
        verify_original_source(name, (ROOT / name).read_bytes())
    print("Verified exact original source bytes of all eight PNGs")
    if args.apk:
        verify_apk(args.apk, args.aapt2)
    print("Approved brand artwork verified")
