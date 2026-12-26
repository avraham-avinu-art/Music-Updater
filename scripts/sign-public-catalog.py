"""Sign only a freshly built public catalog manifest with the installed app identity."""
import base64
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

CERT = "bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4"


def sign():
    raw = base64.b64decode("".join(os.environ.pop("MUSIC_UPDATER_SIGNING_BACKUP_B64").split()), validate=True)
    if not 0 < len(raw) <= 32768:
        raise ValueError("Invalid signing backup size")
    with tempfile.TemporaryDirectory() as private, zipfile.ZipFile(io.BytesIO(raw)) as archive:
        config = json.loads(archive.read("signing.json"))
        filename = "music-updater-release.p12"
        if config.get("application_id") != "com.musicupdater.app" or config.get("keystore_filename") != filename:
            raise ValueError("Unexpected signing configuration")
        key = Path(private) / filename
        key.write_bytes(archive.read(filename))
        env = dict(os.environ, CATALOG_STORE_PASS=config["store_password"],
                   CATALOG_KEY_PASS=config.get("key_password", config["store_password"]))
        subprocess.run(["java", "scripts/CatalogEnvelopeSigner.java", str(key), config["alias"],
                        "distribution/catalog-manifest.json", "distribution/catalog.json", CERT],
                       env=env, check=True)


if __name__ == "__main__":
    sign()
