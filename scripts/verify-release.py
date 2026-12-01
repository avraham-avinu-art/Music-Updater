#!/usr/bin/env python3
"""Select and verify the exact signed APK used by the Windows runtime gate.

`fingerprint` prints the production-source fingerprint for releases/manifest.json.
`verify --require-release` only accepts the permanent-signed release manifest.
Development fallback is an explicit separate option, and never applies when
release is required or a present manifest is stale/invalid.
The script reads public APK/certificate data only; no signing key is needed.
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile


PACKAGE = "com.musicupdater.app"
SIGNER = "bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4"
PUBLIC_TEST_CERTIFICATES = frozenset({
    # AOSP public testkey: its private key is not a production identity.
    "a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc",
})
FINGERPRINT_ALGORITHM = "sha256-path-nul-sha256-v1"
SOURCE_FILES = (
    "build.gradle", "settings.gradle", "gradle.properties", "gradlew", "gradlew.bat",
    "app/build.gradle", "app/proguard-rules.pro",
)
SOURCE_DIRECTORIES = ("gradle", "app/src/main", "app/src/release", "app/libs")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def repository_path(root, value):
    path = (root / value).resolve()
    try:
        path.relative_to(root)
    except ValueError as failure:
        raise ValueError("The artifact or manifest path must stay inside the checkout") from failure
    return path


def fingerprint(root):
    for required in ("app/build.gradle", "app/src/main/AndroidManifest.xml"):
        if not (root / required).is_file():
            raise ValueError("Production source is missing: " + required)
    paths = {root / name for name in SOURCE_FILES if (root / name).is_file()}
    for name in SOURCE_DIRECTORIES:
        directory = root / name
        if directory.is_dir():
            paths.update(path for path in directory.rglob("*") if path.is_file())
    digest = hashlib.sha256()
    for path in sorted(paths, key=lambda item: item.relative_to(root).as_posix()):
        relative = path.relative_to(root).as_posix()
        if path.is_symlink():
            raise ValueError("A production input is a symlink: " + relative)
        digest.update(relative.encode("utf-8") + b"\0" + sha256(path).encode("ascii") + b"\n")
    return {"algorithm": FINGERPRINT_ALGORITHM, "sha256": digest.hexdigest(), "fileCount": len(paths)}


def expected_hash(value, label):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9a-fA-F]{64}", value):
        raise ValueError(label + " must be a SHA-256 hexadecimal digest")
    return value.lower()


def run_tool(arguments):
    result = subprocess.run(arguments, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=90)
    if result.returncode:
        raise ValueError(Path(arguments[0]).name + " rejected the APK:\n" + result.stdout.strip())
    return result.stdout


def validate_zip_integrity(apk):
    try:
        with zipfile.ZipFile(apk) as archive:
            bad = archive.testzip()
            if bad is not None:
                raise ValueError("APK ZIP integrity check failed for entry: " + bad)
    except (zipfile.BadZipFile, RuntimeError, OSError) as failure:
        raise ValueError("APK ZIP integrity check failed: " + str(failure)) from failure


def inspect_apk(apk, apksigner):
    validate_zip_integrity(apk)
    signature = run_tool([str(apksigner), "verify", "--verbose", "--print-certs",
                          "--min-sdk-version", "26", "--max-sdk-version", "36", str(apk)])
    certificates = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})", signature)
    if len(certificates) != 1:
        raise ValueError("Expected exactly one verified APK signer")
    certificate_dn = re.search(r"^Signer #1 certificate DN: (.+)$", signature, re.MULTILINE)
    if not certificate_dn:
        raise ValueError("The verified APK signer certificate has no reported subject")
    # APK verification for minSdk 26 correctly prefers v2/v3 and does not prove
    # its optional JAR signature. Check that signature separately for consumers
    # which still inspect META-INF, using the last pre-v2 platform API.
    with zipfile.ZipFile(apk) as archive:
        has_v1 = any(name.startswith("META-INF/") and name.upper().endswith(".SF")
                     for name in archive.namelist())
    verified_v1 = False
    if has_v1:
        legacy_signature = run_tool([str(apksigner), "verify", "--verbose", "--print-certs",
                                     "--min-sdk-version", "23", "--max-sdk-version", "23", str(apk)])
        legacy_certificates = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})", legacy_signature)
        if [value.lower() for value in legacy_certificates] != [value.lower() for value in certificates]:
            raise ValueError("The APK v1 signature must use the same permanent signer as v2/v3")
        verified_v1 = "Verified using v1 scheme (JAR signing): true" in legacy_signature
    aapt = apksigner.with_name("aapt.exe" if apksigner.suffix == ".bat" else "aapt")
    package = run_tool([str(aapt), "dump", "badging", str(apk)])
    match = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", package, re.MULTILINE)
    if not match:
        raise ValueError("aapt did not return a package name and version")
    return {
        "packageName": match.group(1), "versionCode": int(match.group(2)), "versionName": match.group(3),
        "signerCertificateSha256": certificates[0].lower(),
        "signerCertificateDN": certificate_dn.group(1),
        "debuggable": bool(re.search(r"^application-debuggable\s*$", package, re.MULTILINE)),
        "verifiedV1": verified_v1,
        "verifiedV2": "Verified using v2 scheme (APK Signature Scheme v2): true" in signature,
        "verifiedV3": "Verified using v3 scheme (APK Signature Scheme v3): true" in signature,
    }


def require_permanent_signer(info):
    if info["debuggable"] or "android debug" in info["signerCertificateDN"].lower():
        raise ValueError("An Android debug APK or debug certificate cannot be published as the permanent release")
    if info["signerCertificateSha256"] in PUBLIC_TEST_CERTIFICATES:
        raise ValueError("A public Android test signing key cannot be published as a permanent release")
    if info["signerCertificateSha256"] != SIGNER:
        raise ValueError("The APK does not retain the original permanent signing certificate")
    if not (info["verifiedV2"] or info["verifiedV3"]):
        raise ValueError("The release needs a verified APK v2 or v3 signature")


def verify_previous_release(root, record, current, apksigner):
    if not isinstance(record, dict):
        raise ValueError("previousRelease must be an object")
    artifact = record.get("apkPath")
    if not isinstance(artifact, str) or not artifact.endswith(".apk"):
        raise ValueError("previousRelease.apkPath must name the previous committed APK")
    previous = repository_path(root, artifact)
    if not previous.is_file():
        raise ValueError("The previous release APK is missing from the checkout")
    digest = sha256(previous)
    if digest != expected_hash(record.get("apkSha256"), "previousRelease.apkSha256"):
        raise ValueError("The previous release APK does not match its recorded hash")
    info = inspect_apk(previous, apksigner)
    require_permanent_signer(info)
    if info["packageName"] != current["packageName"]:
        raise ValueError("Previous and current release package names do not match")
    for key in ("versionCode", "versionName", "signerCertificateSha256"):
        if info[key] != record.get(key):
            raise ValueError("Verified previous APK does not match previousRelease field: " + key)
    if info["signerCertificateSha256"] != current["signerCertificateSha256"]:
        raise ValueError("Previous and current releases must have the same permanent signer")
    if info["versionCode"] >= current["versionCode"]:
        raise ValueError("The new release versionCode must be greater than the previous release")
    return dict(info, apkPath=previous.relative_to(root).as_posix(), apkSha256=digest,
                apkSize=previous.stat().st_size)


def verify(args, root):
    manifest_path = repository_path(root, args.manifest)
    source = fingerprint(root)
    manifest = None
    if manifest_path.is_file():
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        if not isinstance(manifest, dict) or manifest.get("schemaVersion") != 1:
            raise ValueError("Unsupported release manifest schema")
        if manifest.get("sourceFingerprint") != source:
            raise ValueError("The signed release belongs to different production source. Rebuild/sign and update releases/manifest.json; a stale release cannot pass this gate.")
        if manifest.get("packageName") != PACKAGE:
            raise ValueError("The release manifest names a different package")
        if expected_hash(manifest.get("signerCertificateSha256"), "signerCertificateSha256") != SIGNER:
            raise ValueError("The release manifest does not retain the original signing certificate")
        artifact = manifest.get("apkPath")
        if not isinstance(artifact, str) or not artifact.endswith(".apk"):
            raise ValueError("apkPath must name an APK inside the checkout")
        apk = repository_path(root, artifact)
        mode = "signed-release"
    else:
        if args.require_release:
            raise ValueError("A permanent-signed release manifest is required; development fallback is disabled")
        if not args.fallback_apk:
            raise ValueError("No release manifest exists and no development fallback APK was supplied")
        apk = repository_path(root, args.fallback_apk)
        mode = "development-debug"
    if not apk.is_file():
        raise ValueError("Selected APK does not exist: " + str(apk))
    digest, size = sha256(apk), apk.stat().st_size
    if manifest:
        if digest != expected_hash(manifest.get("apkSha256"), "apkSha256") or size != manifest.get("apkSize"):
            raise ValueError("The signed APK bytes do not match the release manifest hash and size")
    apksigner = Path(args.apksigner).resolve()
    info = inspect_apk(apk, apksigner)
    if info["packageName"] != PACKAGE:
        raise ValueError("Selected APK does not contain the production package")
    if manifest:
        require_permanent_signer(info)
        if not all(info.get(field) is True for field in ("verifiedV1", "verifiedV2", "verifiedV3")):
            raise ValueError("The current release must verify all three APK signing schemes (v1, v2, v3)")
        for key in ("versionCode", "versionName", "signerCertificateSha256"):
            if info[key] != manifest.get(key):
                raise ValueError("Verified APK does not match release manifest field: " + key)
        gradle = (root / "app/build.gradle").read_text(encoding="utf-8")
        version_code = re.search(r"\bversionCode\s+(\d+)", gradle)
        version_name = re.search(r"\bversionName\s+['\"]([^'\"]+)['\"]", gradle)
        if not version_code or not version_name or int(version_code.group(1)) != info["versionCode"] or version_name.group(1) != info["versionName"]:
            raise ValueError("Release APK version differs from the current production build configuration")
    report = dict(info, mode=mode, apkPath=apk.relative_to(root).as_posix(), apkSha256=digest,
                  apkSize=size, sourceFingerprint=source)
    if manifest and "previousRelease" in manifest:
        report["previousRelease"] = verify_previous_release(root, manifest["previousRelease"], info, apksigner)
    if args.output_apk:
        destination = repository_path(root, args.output_apk)
        destination.parent.mkdir(parents=True, exist_ok=True)
        if destination != apk:
            shutil.copyfile(apk, destination)
        if sha256(destination) != digest:
            raise ValueError("The selected APK changed during artifact copying")
    if args.output_report:
        report_path = repository_path(root, args.output_report)
        report_path.parent.mkdir(parents=True, exist_ok=True)
        report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.github_output:
        with Path(args.github_output).open("a", encoding="utf-8") as output:
            output.write("mode=" + mode + "\nsha256=" + digest + "\n")
    print(json.dumps(report, ensure_ascii=False, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("fingerprint", help="Print the exact sourceFingerprint object for the release manifest")
    check = commands.add_parser("verify", help="Verify a signed release; development fallback requires explicit opt-in")
    check.add_argument("--manifest", default="releases/manifest.json")
    check.add_argument("--require-release", action="store_true", help="Fail if the permanent-signed release manifest is absent; never use debug fallback")
    check.add_argument("--fallback-apk")
    check.add_argument("--apksigner", required=True)
    check.add_argument("--output-apk")
    check.add_argument("--output-report")
    check.add_argument("--github-output")
    args = parser.parse_args()
    try:
        root = args.root.resolve()
        if args.command == "fingerprint":
            print(json.dumps(fingerprint(root), indent=2))
        else:
            verify(args, root)
    except (OSError, ValueError, subprocess.TimeoutExpired) as failure:
        print("Release verification failed: " + str(failure), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
