"""Check the exact Android package before and after permanent signing."""
import os
import pathlib
import re
import subprocess
import sys
import zipfile

apk = pathlib.Path(sys.argv[1])
tool = pathlib.Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/aapt"
info = subprocess.check_output([str(tool), "dump", "badging", str(apk)], text=True)
if not re.search(r"^package: name='com\.musicupdater\.app\.personal' ", info, re.M):
    raise SystemExit("Wrong personal application ID")
if "application-debuggable" in info and "--debug" not in sys.argv:
    raise SystemExit("Debug build not allowed")
with zipfile.ZipFile(apk) as archive:
    for name in archive.namelist():
        if name.startswith(("music-catalog/names.", "music-catalog/excluded")):
            raise SystemExit("Built-in source records in personal package")
        if name.endswith(".dex"):
            code=archive.read(name)
            for base in (b"https://music.newsupdates.click/",b"https://nigun.pages.dev/",
                         b"https://newsmusic.blogspot.com/",b"https://shir-bot.ze-kal.top/"):
                if base in code:
                    raise SystemExit("Built-in source URL in personal package: "+base.decode())
    assets = [name for name in archive.namelist() if name.startswith("assets/")]
    if any("catalog" in name.lower() or name.endswith((".db", ".sqlite", ".gz")) for name in assets):
        raise SystemExit("Personal APK unexpectedly contains catalog data")
    if not {"assets/brand-logo.png","assets/brand-wordmark.webp"}.issubset(assets):
        raise SystemExit("Personal APK is missing branding")
print("Personal APK identity and asset isolation verified")
