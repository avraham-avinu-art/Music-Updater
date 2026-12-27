#!/usr/bin/env python3
"""Sign a previously built APK with the original release certificate, never a fallback key."""
import base64
import hashlib
import io
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import zipfile

CERT = "bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4"
PACKAGE = "com.musicupdater.app"

def run(args, env=None):
    p = subprocess.run(args, capture_output=True, env=env)
    if p.returncode:
        # Do not print subprocess output from signing commands.
        raise RuntimeError("Android signing/verification command failed: " + pathlib.Path(args[0]).name)
    return p.stdout

def verify(signer, path):
    # Verify all three signature schemes, including V1 on an Android level
    # below V2 support. The declared app minSdk remains unchanged (26).
    report = run([signer, "verify", "--min-sdk-version", "23", "--verbose", "--print-certs", str(path)]).decode()
    fingerprints = re.findall(r"Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]+)", report)
    if fingerprints != [CERT]:
        raise ValueError("APK does not use the original permanent signing certificate")
    for scheme in ("v1", "v2", "v3"):
        if not re.search(r"Verified using "+scheme+r" scheme.*: true", report):
            raise ValueError("Missing required signature scheme: "+scheme)
    return report

def payload(path):
    with zipfile.ZipFile(path) as z:
        if len(set(z.namelist())) != len(z.namelist()):
            raise ValueError("Duplicate ZIP entry")
        return {n: hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist()
                if not re.match(r"(?i)^META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)$", n)}

def identity(aapt, path, expected_package=PACKAGE):
    info = run([aapt, "dump", "badging", str(path)]).decode()
    m = re.search(r"(?m)^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", info)
    if not m or m[1] != expected_package or not re.fullmatch(r"1\.0\.\d+(?:-native-preview)?", m[3]):
        raise ValueError("Unexpected application/version")
    if "application-debuggable" in info:
        raise ValueError("Debuggable APK cannot be published")
    return m.groups()

def main():
    source=pathlib.Path(sys.argv[1])
    out=pathlib.Path(sys.argv[2])
    sdk=pathlib.Path(os.environ["ANDROID_HOME"])/"build-tools/35.0.0"
    signer=str(sdk/"apksigner")
    aapt=str(sdk/"aapt")
    personal = len(sys.argv)==4 and sys.argv[3]=="--personal"
    package,code,version=identity(aapt,source,PACKAGE+".personal" if personal else PACKAGE)
    expected=os.environ.get("EXPECTED_VERSION","")
    if expected and version!=expected:
        raise ValueError("Source APK does not match requested version")
    if len(sys.argv)==4 and not personal:
        # Publish the actual Gesher-tested bytes, not a second signing output.
        import shutil
        tested=pathlib.Path(sys.argv[3])
        report=verify(signer,tested)
        if identity(aapt,tested)!=(package,code,version) or payload(source)!=payload(tested):
            raise ValueError("Gesher-tested APK does not match the Android-tested payload")
        out.mkdir(exist_ok=True)
        signed=out/f"Music-Updater-{version}.apk"
        shutil.copyfile(tested,signed)
        (out/"signing-verification.txt").write_text(report,encoding="utf-8")
        (out/"SHA256SUMS.txt").write_text(hashlib.sha256(signed.read_bytes()).hexdigest()+"  "+signed.name+"\n",encoding="ascii")
        (out/"version.txt").write_text(version+"\n",encoding="ascii")
        print("Reusing exact Gesher-tested permanent APK:",version)
        return
    backup=os.environ.pop("MUSIC_UPDATER_SIGNING_BACKUP_B64","")
    if not backup:
        raise SystemExit("Missing repository Actions secret MUSIC_UPDATER_SIGNING_BACKUP_B64. Permanent signing required; no fallback.")
    stage="decode-base64"
    try:
        raw=base64.b64decode("".join(backup.split()),validate=True)
        print("Signing secret decoded",flush=True)
        stage="validate-backup-structure"
        with tempfile.TemporaryDirectory(prefix="music-signing-") as td:
            td=pathlib.Path(td)
            with zipfile.ZipFile(io.BytesIO(raw)) as z:
                if len(raw)>32768 or set(z.namelist()) != {"music-updater-release.p12","signing.json","README-PRIVATE.txt"}:
                    raise ValueError("Unexpected private signing backup format")
                stage="validate-key-configuration"
                config=json.loads(z.read("signing.json"))
                if config.get("application_id") != PACKAGE or config.get("keystore_filename") != "music-updater-release.p12":
                    raise ValueError("Unexpected key configuration")
                key=td/"signing.p12"
                key.write_bytes(z.read("music-updater-release.p12"))
                key.chmod(0o600)
            env=os.environ.copy()
            env["SIGNING_PASS"]=config["store_password"]
            env["SIGNING_KEY_PASS"]=config.get("key_password",config["store_password"])
            alias=config["alias"]
            stage="export-certificate"
            der=run(["keytool","-exportcert","-keystore",str(key),"-storetype","PKCS12","-alias",alias,"-storepass:env","SIGNING_PASS"],env)
            stage="compare-original-certificate"
            if hashlib.sha256(der).hexdigest()!=CERT:
                raise ValueError("Signing key certificate differs from original release")
            print("Original signing certificate verified",flush=True)
            stage="sign-apk"
            out.mkdir(exist_ok=True)
            signed=out/(f"Music-Updater-Personal-{version}.apk" if personal else f"Music-Updater-{version}.apk")
            run([signer,"sign","--ks",str(key),"--ks-key-alias",alias,
                 "--ks-pass","env:SIGNING_PASS","--key-pass","env:SIGNING_KEY_PASS",
                 "--v1-signing-enabled","true","--v2-signing-enabled","true",
                 "--v3-signing-enabled","true","--v4-signing-enabled","false",
                 "--out",str(signed),str(source)],env)
            stage="verify-apk-signatures"
            report=verify(signer,signed)
            print("All original-certificate signature schemes verified",flush=True)
            stage="verify-unchanged-apk-payload"
            if identity(aapt,signed,package)!=(package,code,version) or payload(source)!=payload(signed):
                raise ValueError("APK application content or version changed during signing")
            (out/"signing-verification.txt").write_text(report,encoding="utf-8")
            (out/"SHA256SUMS.txt").write_text(hashlib.sha256(signed.read_bytes()).hexdigest()+"  "+signed.name+"\n",encoding="ascii")
            (out/"version.txt").write_text(version+"\n",encoding="ascii")
            print("Verified original release certificate, v1/v2/v3 and unchanged APK payload:",version)
    except (ValueError,KeyError,zipfile.BadZipFile,RuntimeError,OSError):
        raise SystemExit("Permanent signing failed at stage: "+stage+". No publication attempted.") from None

if __name__=="__main__":
    main()
