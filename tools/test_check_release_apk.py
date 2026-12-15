"""Offline release checks with synthetic APKs and apksigner output."""

import importlib.util
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tools/check_release_apk.py"
sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("check_release_apk", SCRIPT)
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)
GOOD_SIGNATURE = (
    "Verified using v2 scheme (APK Signature Scheme v2): true\n"
    "Verified using v3 scheme (APK Signature Scheme v3): true\n"
    "Number of signers: 1\n"
    f"Signer #1 certificate SHA-256 digest: {checker.RELEASE_CERT_SHA256}\n"
)
GOOD_MANIFEST = (
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
    'package="com.rassvet.lecturial2"><application android:allowBackup="false" '
    'android:debuggable="false" android:usesCleartextTraffic="false" /></manifest>'
)


class ReleaseApkTest(unittest.TestCase):
    def setUp(self):
        # Keep even temporary test data inside the checkout.
        self.temp = tempfile.TemporaryDirectory(dir=ROOT)
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.apk = self.directory / "release with spaces.apk"
        self.signer = self.directory / "fake signer.py"
        self.manifest = self.directory / "AndroidManifest.xml"
        self.write_apk()
        self.write_signer()
        self.manifest.write_text(GOOD_MANIFEST, encoding="utf-8")

    def write_apk(self, entries=None):
        with zipfile.ZipFile(self.apk, "w") as archive:
            for name, data in (entries or {"classes.dex": b"clean", "resources.arsc": b"clean"}).items():
                archive.writestr(name, data)

    def write_signer(self, output=GOOD_SIGNATURE, code=0):
        self.signer.write_text(
            "import sys\n"
            "assert sys.argv[1:4] == ['verify', '--verbose', '--print-certs']\n"
            f"print({output!r})\nsys.exit({code})\n", encoding="utf-8")

    def run_check(self, manifest=True):
        command = [sys.executable, "-I", str(SCRIPT), str(self.apk), "--apksigner", str(self.signer)]
        if manifest:
            command += ["--manifest", str(self.manifest)]
        return subprocess.run(command, capture_output=True, text=True)

    def test_clean_apk(self):
        result = self.run_check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_signature_failures(self):
        cases = [
            (GOOD_SIGNATURE.replace(checker.RELEASE_CERT_SHA256, "0" * 64), "certificate"),
            (GOOD_SIGNATURE.replace("v2): true", "v2): false"), "v2"),
            (GOOD_SIGNATURE.replace("v3): true", "v3): false"), "v3"),
            (GOOD_SIGNATURE.replace("Number of signers: 1", "Number of signers: 2") +
             f"Signer #2 certificate SHA-256 digest: {checker.RELEASE_CERT_SHA256}\n", "one signer"),
            ("", "signature"),
        ]
        for output, message in cases:
            with self.subTest(message=message):
                self.write_signer(output)
                result = self.run_check()
                self.assertEqual(result.returncode, 1)
                self.assertIn(message, result.stdout)

    def test_signer_failure_and_missing_signer(self):
        self.write_signer(code=1)
        self.assertEqual(self.run_check().returncode, 1)
        self.signer.unlink()
        self.assertEqual(self.run_check().returncode, 1)
        with patch.dict(os.environ, {}, clear=True):
            self.assertIsNone(checker.find_apksigner())
            self.assertEqual(checker.check_signature(self.apk, None), ["signature: apksigner not found"])

    def test_sdk_discovery_uses_highest_version(self):
        executable = "apksigner.bat" if os.name == "nt" else "apksigner"
        for version in ("9.0.0", "35.0.0", "36.0.0-rc2", "36.0.0-rc10", "36.0.0"):
            directory = self.directory / "build-tools" / version
            directory.mkdir(parents=True)
            (directory / executable).touch()
        with patch.dict(os.environ, {"ANDROID_HOME": str(self.directory), "ANDROID_SDK_ROOT": ""}):
            self.assertEqual(checker.find_apksigner().parent.name, "36.0.0")
            (self.directory / "build-tools/36.0.0" / executable).unlink()
            self.assertEqual(checker.find_apksigner().parent.name, "36.0.0-rc10")

    def test_forbidden_entry_names(self):
        names = ["assets/map/grid", "assets/radio/data", "assets/map/", "assets/radio/"]
        names += ["nested/" + name for name in sorted(checker.BUILDING_FILES | checker.SECRET_FILES)]
        names += ["nested/signing" + suffix for suffix in checker.SECRET_SUFFIXES]
        for name in names:
            with self.subTest(name=name):
                self.write_apk({name: b"do-not-print-this-secret"})
                result = self.run_check()
                self.assertEqual(result.returncode, 1)
                self.assertIn(name, result.stdout)
                self.assertNotIn("do-not-print-this-secret", result.stdout + result.stderr)

    def test_secret_bytes_in_every_entry(self):
        for name in ("classes.dex", "classes2.dex", "resources.arsc", "assets/file"):
            for pattern in checker.SECRET_PATTERNS:
                with self.subTest(name=name, pattern=pattern):
                    self.write_apk({name: b"before-sensitive" + pattern + b"after-sensitive"})
                    result = self.run_check()
                    self.assertEqual(result.returncode, 1)
                    self.assertIn(name, result.stdout)
                    self.assertIn(pattern.decode(), result.stdout)
                    self.assertNotIn("before-sensitive", result.stdout + result.stderr)
                    self.assertNotIn("after-sensitive", result.stdout + result.stderr)

    def test_pattern_crosses_read_boundary(self):
        self.write_apk({"classes.dex": b"x" * (1024 * 1024 - 3) + b"sb_secret_hidden"})
        self.assertIn("sb_secret_", "\n".join(checker.check_entries(self.apk)))

    def test_manifest_failures(self):
        cases = [
            (GOOD_MANIFEST.replace('debuggable="false"', 'debuggable="true"'), "debuggable"),
            (GOOD_MANIFEST.replace('android:allowBackup="false"', ''), "allowBackup"),
            (GOOD_MANIFEST.replace('allowBackup="false"', 'allowBackup="true"'), "allowBackup"),
            (GOOD_MANIFEST.replace('usesCleartextTraffic="false"', 'usesCleartextTraffic="true"'), "usesCleartextTraffic"),
            (GOOD_MANIFEST.replace('<application', '<uses-permission android:name="android.permission.CAMERA"/><application'), "CAMERA"),
        ]
        for tag in ("activity", "service", "receiver", "provider"):
            cases.append((GOOD_MANIFEST.replace(' /></manifest>',
                f'><{tag} android:name=".Unexpected" android:exported="true" /></application></manifest>'), "Unexpected"))
        for manifest, message in cases:
            with self.subTest(message=message):
                self.manifest.write_text(manifest, encoding="utf-8")
                result = self.run_check()
                self.assertEqual(result.returncode, 1)
                self.assertIn(message, result.stdout)

    def test_source_manifests_match_allowlists(self):
        merged = ET.fromstring(GOOD_MANIFEST)
        application = merged.find("application")
        for module in ("app", "navigator"):
            build = (ROOT / module / "build.gradle.kts").read_text(encoding="utf-8")
            namespace = re.search(r'namespace = "([^"]+)"', build)[1]
            source = ET.parse(ROOT / module / "src/main/AndroidManifest.xml").getroot()
            for permission in source.findall("uses-permission"):
                merged.append(permission)
            for component in source.findall("application/*"):
                if component.tag in ("activity", "service", "receiver", "provider"):
                    name = checker.component_name(component.get(checker.ANDROID + "name"), namespace)
                    component.set(checker.ANDROID + "name", name)
                    application.append(component)
        ET.SubElement(merged, "uses-permission", {checker.ANDROID + "name":
            "com.rassvet.lecturial2.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"})
        ET.SubElement(application, "receiver", {checker.ANDROID + "name":
            "androidx.profileinstaller.ProfileInstallReceiver", checker.ANDROID + "exported": "true"})
        ET.ElementTree(merged).write(self.manifest, encoding="utf-8")
        result = self.run_check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_manifest_optional_and_bad_files(self):
        result = self.run_check(manifest=False)
        self.assertEqual(result.returncode, 0)
        self.assertIn("manifest: not checked", result.stdout)
        self.manifest.write_text("invalid XML", encoding="utf-8")
        self.assertEqual(self.run_check().returncode, 1)
        self.manifest.unlink()
        self.assertEqual(self.run_check().returncode, 1)
        self.apk.write_bytes(b"not a ZIP")
        self.assertEqual(self.run_check(manifest=False).returncode, 1)

    def test_usage_error(self):
        result = subprocess.run([sys.executable, "-I", str(SCRIPT)], capture_output=True)
        self.assertEqual(result.returncode, 2)


if __name__ == "__main__":
    unittest.main()
