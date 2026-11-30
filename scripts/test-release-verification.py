#!/usr/bin/env python3
"""Regression tests for release publication and same-signer upgrade admission.

APK cryptography is exercised by verify-release.py against the real release in
CI. These fixtures isolate the publication guards, especially fail-closed
behavior, from Android SDK availability.
"""

import argparse
from contextlib import redirect_stdout
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("release_verification", Path(__file__).with_name("verify-release.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class ReleasePublicationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / "app/src/main").mkdir(parents=True)
        (self.root / "app/src/main/AndroidManifest.xml").write_text("<manifest />\n")
        (self.root / "app/build.gradle").write_text("versionCode 6\nversionName '1.0.5'\n")
        (self.root / "releases").mkdir()
        self.current = self.root / "releases/current.apk"
        self.previous = self.root / "releases/previous.apk"
        self.current.write_bytes(b"current signed APK fixture")
        self.previous.write_bytes(b"previous signed APK fixture")
        self.info = {
            "packageName": release.PACKAGE, "versionCode": 6, "versionName": "1.0.5",
            "signerCertificateSha256": release.SIGNER,
            "signerCertificateDN": "CN=Music Updater, O=Music Updater", "debuggable": False,
            "verifiedV1": True, "verifiedV2": True, "verifiedV3": True,
        }
        self.previous_info = dict(self.info, versionCode=5, versionName="1.0.4", verifiedV1=False, verifiedV3=False)
        self.manifest = {
            "schemaVersion": 1, "packageName": release.PACKAGE,
            "versionCode": 6, "versionName": "1.0.5", "signerCertificateSha256": release.SIGNER,
            "apkPath": "releases/current.apk", "apkSha256": release.sha256(self.current),
            "apkSize": self.current.stat().st_size, "sourceFingerprint": release.fingerprint(self.root),
            "previousRelease": {
                "apkPath": "releases/previous.apk", "apkSha256": release.sha256(self.previous),
                "versionCode": 5, "versionName": "1.0.4", "signerCertificateSha256": release.SIGNER,
            },
        }
        self.args = argparse.Namespace(
            manifest="releases/manifest.json", require_release=True,
            fallback_apk="releases/current.apk", apksigner="/unused/apksigner",
            output_apk="selected/production.apk", output_report="selected/report.json", github_output=None,
        )

    def save_manifest(self):
        (self.root / self.args.manifest).write_text(json.dumps(self.manifest))

    def verify(self):
        def inspect(path, _signer):
            return dict(self.previous_info if path == self.previous else self.info)
        with patch.object(release, "inspect_apk", side_effect=inspect), redirect_stdout(io.StringIO()):
            release.verify(self.args, self.root)

    def assert_rejected(self, message):
        with self.assertRaisesRegex(ValueError, message):
            self.verify()
        self.assertFalse((self.root / self.args.output_apk).exists(), "Rejected bytes were published")
        self.assertFalse((self.root / self.args.output_report).exists(), "Rejected release got a success report")

    def test_missing_manifest_never_uses_debug_fallback_when_release_required(self):
        self.assert_rejected("release manifest is required")

    def test_stale_production_source_never_falls_back(self):
        self.save_manifest()
        (self.root / "app/src/main/AndroidManifest.xml").write_text("<manifest changed='true' />\n")
        self.assert_rejected("different production source")

    def test_manifest_cannot_change_the_permanent_certificate(self):
        self.manifest["signerCertificateSha256"] = "1" * 64
        self.save_manifest()
        self.assert_rejected("original signing certificate")

    def test_actual_current_certificate_must_match_permanent_identity(self):
        self.save_manifest()
        self.info["signerCertificateSha256"] = "2" * 64
        self.assert_rejected("original permanent signing certificate")

    def test_debug_certificate_is_rejected_even_with_a_claimed_production_manifest(self):
        self.save_manifest()
        self.info["signerCertificateDN"] = "CN=Android Debug, O=Android, C=US"
        self.assert_rejected("debug certificate cannot be published")

    def test_public_aosp_testkey_is_explicitly_rejected(self):
        self.save_manifest()
        self.info.update(signerCertificateDN="CN=Android, O=Android",
                         signerCertificateSha256="a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc")
        self.assert_rejected("public Android test signing key")

    def test_current_release_requires_each_signature_scheme(self):
        self.save_manifest()
        for field in ("verifiedV1", "verifiedV2", "verifiedV3"):
            with self.subTest(field=field):
                self.info[field] = False
                self.assert_rejected("all three APK signing schemes")
                self.info[field] = True

    def test_zip_integrity_rejects_changed_entry_even_with_valid_zip_directory(self):
        fixture = self.root / "fixture.apk"
        with zipfile.ZipFile(fixture, "w", compression=zipfile.ZIP_STORED) as archive:
            archive.writestr("assets/logo.png", b"original-payload")
        release.validate_zip_integrity(fixture)
        fixture.write_bytes(fixture.read_bytes().replace(b"original-payload", b"modified-payload"))
        with self.assertRaisesRegex(ValueError, "APK ZIP integrity check failed"):
            release.validate_zip_integrity(fixture)

    def test_debuggable_release_is_rejected(self):
        self.save_manifest()
        self.info["debuggable"] = True
        self.assert_rejected("debug certificate cannot be published")

    def test_previous_apk_cannot_be_replaced_under_the_same_record(self):
        self.save_manifest()
        self.previous.write_bytes(b"unrelated earlier download")
        self.assert_rejected("previous release APK does not match its recorded hash")

    def test_previous_signer_mismatch_is_not_an_upgrade(self):
        self.save_manifest()
        self.previous_info["signerCertificateSha256"] = "3" * 64
        self.assert_rejected("original permanent signing certificate")

    def test_same_or_lower_version_is_not_published_as_an_upgrade(self):
        self.previous_info.update(versionCode=6, versionName="1.0.5")
        self.manifest["previousRelease"].update(versionCode=6, versionName="1.0.5")
        self.save_manifest()
        self.assert_rejected("versionCode must be greater")

    def test_manifest_cannot_mislabel_the_previous_version(self):
        self.manifest["previousRelease"]["versionName"] = "0.0.1"
        self.save_manifest()
        self.assert_rejected("previousRelease field: versionName")

    def test_verified_previous_identity_is_carried_into_the_windows_report(self):
        self.save_manifest()
        self.verify()
        report = json.loads((self.root / self.args.output_report).read_text())
        self.assertEqual("signed-release", report["mode"])
        self.assertEqual(release.SIGNER, report["previousRelease"]["signerCertificateSha256"])
        self.assertEqual(5, report["previousRelease"]["versionCode"])
        self.assertEqual(release.sha256(self.previous), report["previousRelease"]["apkSha256"])
        self.assertEqual(self.current.read_bytes(), (self.root / self.args.output_apk).read_bytes())

    def test_explicit_development_fallback_remains_labelled_as_development(self):
        self.args.require_release = False
        self.info.update(debuggable=True, signerCertificateDN="CN=Android Debug", signerCertificateSha256="4" * 64)
        self.verify()
        report = json.loads((self.root / self.args.output_report).read_text())
        self.assertEqual("development-debug", report["mode"])


if __name__ == "__main__":
    unittest.main()
