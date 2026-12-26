"""Enforce separation of native resources, web fixtures and host test data."""
from pathlib import Path
import re
import sys
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/text"))
from generate import MAIN, read_strings

def audit(apk):
    messages = read_strings(MAIN / "res/values/strings.xml")
    with ZipFile(apk) as archive:
        extras = [name for name in archive.namelist() if name == "app-text.properties"
                  or name.startswith("assets/fonts/")
                  or name in {"assets/index.html", "assets/texts.js", "assets/app.js",
                              "assets/calendar.css", "assets/style.css"}]
        if extras:
            raise ValueError(f"Unexpected host or reference UI files in APK: {extras}")
        dex = [archive.read(name) for name in archive.namelist() if re.fullmatch(r"classes[0-9]*\.dex", name)]
        if not dex or "resources.arsc" not in archive.namelist():
            raise ValueError("Missing Android code or resource table")
        # Short labels may also occur in the artist lexicon or parser rules.
        copied = [key for key, value in messages.items()
                  if len(value) >= 32 and re.search("[א-ת]", value)
                  and any(value.encode() in code for code in dex)]
        if copied:
            raise ValueError(f"UI sentences embedded in DEX: {copied}")

if __name__ == "__main__":
    audit(sys.argv[1])
