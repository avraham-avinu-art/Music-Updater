#!/usr/bin/env python3
"""Check approved pixels and the Android resource references that select them."""
import argparse
import hashlib
import io
import re
import subprocess
import zipfile
from pathlib import Path

from PIL import Image, ImageChops

ROOT = Path(__file__).resolve().parents[1] / "app/src/main"
# RGBA digests of the approved original artwork.
APPROVED = {
    "assets/brand-logo.png": (192, "f079d8e65c47ac6f4319f7e08052190fa9dc1a63ccee84e036617109a8c6ae91"),
    "res/drawable-nodpi/brand_icon.png": (192, "f079d8e65c47ac6f4319f7e08052190fa9dc1a63ccee84e036617109a8c6ae91"),
    "res/mipmap-mdpi/ic_launcher.png": (48, "aba06cc6e364d521ee5731432b874a2a5d0293b864efb2470050b5c2ceaff94d"),
    "res/mipmap-hdpi/ic_launcher.png": (72, "38ea5f7ac4a8ed8ab30cc3f3ba987c5fac22d16bce9cad524d21a629bc164283"),
    "res/mipmap-xhdpi/ic_launcher.png": (96, "4bef97c16fb133333c755cc6e4a1e003aed518fd487a232a9b15ff1157b67a67"),
    "res/mipmap-xxhdpi/ic_launcher.png": (144, "512e4f5bf8032a9aea6addecf039db8bbc5fa6a72a53e15e1264a5630697fe16"),
    "res/mipmap-xxxhdpi/ic_launcher.png": (192, "f079d8e65c47ac6f4319f7e08052190fa9dc1a63ccee84e036617109a8c6ae91"),
}

# Preserve the original source bytes, not merely identical decoded pixels.
# Prevent accidental metadata edits or replacement during a later re-export.
ORIGINAL_BLOBS = {
    "assets/brand-logo.png": "ae4cc3e811500742f4a3781e91ed532688cd22b3",
    "res/drawable-nodpi/brand_icon.png": "ae4cc3e811500742f4a3781e91ed532688cd22b3",
    "res/mipmap-hdpi/ic_launcher.png": "5c961e0ad37a221fc2b94aae49e1ffda26595970",
    "res/mipmap-mdpi/ic_launcher.png": "d200c940232c594d6fc2c91911523ac5135e77b7",
    "res/mipmap-xhdpi/ic_launcher.png": "9a9054d6cce1ce22a5c0c417339ba742374df18d",
    "res/mipmap-xxhdpi/ic_launcher.png": "c63826e07ecbcd66bb4ec855dca0a8288c6b4fa9",
    "res/mipmap-xxxhdpi/ic_launcher.png": "ae4cc3e811500742f4a3781e91ed532688cd22b3",
}


WORDMARK = "assets/brand-wordmark.webp"
WORDMARK_SHA256 = "e1f567c367b8dee5418d7adaff0984d9db3e98be0917b1454c002a86e4cce82a"


def verify_wordmark(data):
    if hashlib.sha256(data).hexdigest() != WORDMARK_SHA256:
        raise ValueError("Approved Stanga wordmark bytes changed")
    with Image.open(io.BytesIO(data)) as image:
        if image.format != "WEBP" or image.size != (420, 141):
            raise ValueError("Wrong wordmark format or dimensions")
        image.load()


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
        verify_wordmark(archive.read(WORDMARK))
        master = Image.open(io.BytesIO(archive.read(WORDMARK))).convert("RGB")
        spaced = Image.open(io.BytesIO(archive.read("assets/brand-wordmark-spaced.webp"))).convert("RGB")
        if spaced.size != (438,141) or ImageChops.difference(spaced.crop((0,0,308,141)), master.crop((0,0,308,141))).getbbox() or ImageChops.difference(spaced.crop((326,0,438,141)),master.crop((308,0,420,141))).getbbox():
            raise ValueError("Spaced wordmark changed the approved artwork")
        fullbleed=path_for("drawable/launcher_fullbleed","nodpi",".png")
        layer=Image.open(io.BytesIO(archive.read(fullbleed))).convert("RGBA")
        logo=Image.open(io.BytesIO(archive.read("assets/brand-logo.png"))).convert("RGBA")
        if layer.size!=(288,288) or layer.getchannel("A").getextrema()!=(255,255):
            raise ValueError("Adaptive launcher layer is not fully filled")
        for y in range(192):
            for x in range(192):
                pixel=logo.getpixel((x,y))
                if pixel[3]==255 and layer.getpixel((x+48,y+48))!=pixel:
                    raise ValueError("Launcher changed opaque artwork pixels")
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
        reference(path_for("drawable/launcher_foreground", "", ".xml"), "inset", "drawable", "drawable/launcher_fullbleed")
        reference(path_for("drawable/ic_launcher", "", ".xml"), "bitmap", "src", "drawable/brand_icon")
        print(f"Decoded {len(images)} PNGs and verified all brand resource mappings")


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
    print("Verified exact approved source bytes of all seven PNGs")
    verify_wordmark((ROOT / WORDMARK).read_bytes())
    print("Verified exact approved Stanga wordmark bytes and decoding")
    if args.apk:
        verify_apk(args.apk, args.aapt2)
    print("Approved brand artwork verified")
