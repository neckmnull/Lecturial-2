"""Wave-4 Binary, R8 DEX, Build Packaging, Merged-Manifest, Supply-Chain & Live TLS/CORS Audit.

Runs completely read-only against repository build/config/binary artifacts (no production code edits,
no secret values printed or transmitted). Live TLS 1.3 / X.509 / CORS / HSTS checks are gated behind
`LECTURIAL_LIVE_API_AUDIT=1` so offline CI stays deterministic.
"""

from __future__ import annotations

import datetime
import email.utils
import json
import os
import pathlib
import re
import socket
import ssl
import struct
import unittest
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
APP_GRADLE = REPO_ROOT / "app" / "build.gradle.kts"
NAVI_GRADLE = REPO_ROOT / "navigator" / "build.gradle.kts"
SETTINGS_GRADLE = REPO_ROOT / "settings.gradle.kts"
PROGUARD_RULES = REPO_ROOT / "app" / "proguard-rules.pro"
GITIGNORE = REPO_ROOT / ".gitignore"
GIT_EXCLUDE = REPO_ROOT / ".git" / "info" / "exclude"
RELEASE_APK = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
SDK_DEPS = REPO_ROOT / "app" / "build" / "outputs" / "sdk-dependencies" / "release" / "sdkDependencies.txt"
MERGED_RELEASE_MANIFEST = (
    REPO_ROOT
    / "app"
    / "build"
    / "intermediates"
    / "merged_manifests"
    / "release"
    / "processReleaseManifest"
    / "AndroidManifest.xml"
)
LIVE_ENABLED = os.environ.get("LECTURIAL_LIVE_API_AUDIT") == "1"


def _parse_apk_signing_block_ids(apk_bytes: bytes) -> list[int]:
    magic = b"APK Sig Block 42"
    idx = apk_bytes.rfind(magic)
    if idx == -1:
        return []
    size_of_block = struct.unpack("<Q", apk_bytes[idx - 8 : idx])[0]
    block_start = idx + 16 - (size_of_block + 8)
    pos = block_start + 8
    ids: list[int] = []
    while pos < idx - 8:
        pair_len = struct.unpack("<Q", apk_bytes[pos : pos + 8])[0]
        pair_id = struct.unpack("<I", apk_bytes[pos + 8 : pos + 12])[0]
        ids.append(pair_id)
        pos += 8 + pair_len
    return ids


def _public_hosts_from_sect() -> list[tuple[str, str]]:
    """Extract only public hostnames (never secrets or tokens) from sect.txt if present."""
    sect = REPO_ROOT / "sect.txt"
    out: list[tuple[str, str]] = []
    if not sect.exists():
        return out
    for line in sect.read_text(encoding="utf-8", errors="ignore").splitlines():
        if "=" not in line:
            continue
        key, val = [part.strip() for part in line.split("=", 1)]
        if key in ("SUPABASE_URL", "NAVI_ACCESS_URL") and val.startswith("https://"):
            parsed = urllib.parse.urlparse(val)
            if parsed.hostname:
                probe_url = (
                    val.rstrip("/") + "/functions/v1/submit-schedule"
                    if key == "SUPABASE_URL"
                    else val
                )
                out.append((parsed.hostname, probe_url))
    return out


class TestBinaryR8PackagingAndSupplyChainAudit(unittest.TestCase):
    # ------------------------------------------------------------------ A8-1: Plaintext map/radio asset packaging leak

    def test_a8_1_gitignore_excludes_map_and_radio_but_gradle_lacks_asset_exclusion(self) -> None:
        gitignore = GITIGNORE.read_text(encoding="utf-8")
        self.assertIn("navigator/src/main/assets/map/", gitignore)
        self.assertIn("navigator/src/main/assets/radio/", gitignore)

        navi_gradle = NAVI_GRADLE.read_text(encoding="utf-8")
        app_gradle = APP_GRADLE.read_text(encoding="utf-8")
        # FINDING A8-1: Neither navigator/build.gradle.kts nor app/build.gradle.kts excludes
        # git-ignored map/ and radio/ assets from APK packaging during local assembleRelease.
        self.assertNotIn("ignoreAssetsPattern", navi_gradle)
        self.assertNotIn("ignoreAssetsPattern", app_gradle)
        self.assertNotIn("assets/map", navi_gradle)
        self.assertNotIn("assets/map", app_gradle)

    def test_a8_1_local_release_apk_empirical_plaintext_asset_leak_check(self) -> None:
        if not RELEASE_APK.exists():
            self.skipTest("app-release.apk not present in app/build/outputs/apk/release/")
        with zipfile.ZipFile(RELEASE_APK, "r") as zf:
            names = set(zf.namelist())
            leaked_map = sorted(n for n in names if n.startswith("assets/map/"))
            leaked_radio = sorted(n for n in names if n.startswith("assets/radio/"))
        # Empirically verifies A8-1 on the local release APK built on this workspace.
        self.assertGreater(
            len(leaked_map),
            0,
            "Expected to characterize local app-release.apk bundling unencrypted assets/map/*",
        )
        self.assertGreater(
            len(leaked_radio),
            0,
            "Expected to characterize local app-release.apk bundling unencrypted assets/radio/*",
        )

    # ------------------------------------------------------------------ A8-D & A8-2: Release DEX, R8 log stripping, Signing Block

    def test_a8_d_proguard_and_gradle_secret_guard_contracts(self) -> None:
        pg = PROGUARD_RULES.read_text(encoding="utf-8")
        self.assertIn("-assumenosideeffects class android.util.Log", pg)
        self.assertIn("public static int v(", pg)
        self.assertIn("public static int d(", pg)
        self.assertIn("public static int i(", pg)

        app_gradle = APP_GRADLE.read_text(encoding="utf-8")
        self.assertIn("sb_secret_", app_gradle)
        self.assertIn("service_role", app_gradle)
        self.assertIn("isMinifyEnabled = true", app_gradle)
        self.assertIn("isShrinkResources = true", app_gradle)

    def test_a8_d_release_dex_strips_info_logs_and_contains_no_admin_secrets(self) -> None:
        if not RELEASE_APK.exists():
            self.skipTest("app-release.apk not present in app/build/outputs/apk/release/")
        with zipfile.ZipFile(RELEASE_APK, "r") as zf:
            dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
            self.assertGreaterEqual(len(dex_names), 1)
            all_dex = b"".join(zf.read(n) for n in dex_names)

        # VERIFIED DEFENSES (A8-D): Zero admin secrets and complete R8 stripping of info-level logs & interpolated strings
        self.assertEqual(0, all_dex.count(b"sb_secret_"))
        self.assertEqual(0, all_dex.count(b"service_role"))
        self.assertEqual(0, all_dex.count(b"NaviScan"))
        self.assertEqual(0, all_dex.count(b"start: onCreate done"))
        self.assertEqual(0, all_dex.count(b"voice: "))
        # Confirmed facts in release DEX: tutor PBKDF2 mask seed & undocumented arduradiokot.github.io
        self.assertGreaterEqual(all_dex.count(b"Lecturial 2 / tutors"), 1)
        self.assertGreaterEqual(all_dex.count(b"arduradiokot.github.io"), 1)

    def test_a8_2_release_apk_signing_block_v2_only_and_metadata_blocks(self) -> None:
        if not RELEASE_APK.exists():
            self.skipTest("app-release.apk not present in app/build/outputs/apk/release/")
        raw = RELEASE_APK.read_bytes()
        ids = _parse_apk_signing_block_ids(raw)
        # 0x7109871a = APK Signature Scheme v2; 0x504b4453 = Google Play Dependency Info Block; 0xf05368c0 = v3
        self.assertIn(0x7109871A, ids, "APK Signature Scheme v2 must be present")
        self.assertIn(0x504B4453, ids, "Google Play encrypted Dependency Info Block is embedded by default")
        self.assertNotIn(
            0xF05368C0,
            ids,
            "FINDING A8-2: APK Signature Scheme v3 (key rotation lineage) is absent from release APK",
        )
        with zipfile.ZipFile(RELEASE_APK, "r") as zf:
            self.assertIn("META-INF/version-control-info.textproto", zf.namelist())
            vcs = zf.read("META-INF/version-control-info.textproto").decode("utf-8", errors="replace")
            self.assertIn("revision:", vcs)

    # ------------------------------------------------------------------ A8-D & A8-2: Merged Release Manifest & Dependencies

    def test_a8_d_merged_release_manifest_transitive_components_hardened(self) -> None:
        if not MERGED_RELEASE_MANIFEST.exists():
            self.skipTest("Merged release AndroidManifest.xml not present")
        ns = {"android": "http://schemas.android.com/apk/res/android"}
        tree = ET.parse(MERGED_RELEASE_MANIFEST)
        root = tree.getroot()
        app = root.find("application")
        self.assertIsNotNone(app)
        assert app is not None

        self.assertEqual("false", app.attrib.get(f"{{{ns['android']}}}allowBackup"))
        self.assertEqual("false", app.attrib.get(f"{{{ns['android']}}}usesCleartextTraffic"))

        # Signature-level dynamic receiver permission
        perms = {
            p.attrib.get(f"{{{ns['android']}}}name"): p.attrib.get(f"{{{ns['android']}}}protectionLevel")
            for p in root.findall("permission")
        }
        self.assertEqual(
            "signature",
            perms.get("com.rassvet.lecturial2.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"),
        )

        # Verify transitive AAR components
        providers = {
            p.attrib.get(f"{{{ns['android']}}}name"): p.attrib.get(f"{{{ns['android']}}}exported")
            for p in app.findall("provider")
        }
        self.assertEqual("false", providers.get("androidx.startup.InitializationProvider"))

        services = {
            s.attrib.get(f"{{{ns['android']}}}name"): s.attrib.get(f"{{{ns['android']}}}exported")
            for s in app.findall("service")
        }
        self.assertEqual("false", services.get("androidx.room.MultiInstanceInvalidationService"))

        profile_rx = [
            r
            for r in app.findall("receiver")
            if r.attrib.get(f"{{{ns['android']}}}name") == "androidx.profileinstaller.ProfileInstallReceiver"
        ]
        self.assertEqual(1, len(profile_rx))
        self.assertEqual(
            "android.permission.DUMP",
            profile_rx[0].attrib.get(f"{{{ns['android']}}}permission"),
        )

    def test_a8_2_dependency_supply_chain_and_local_git_exclude_audit(self) -> None:
        settings_txt = SETTINGS_GRADLE.read_text(encoding="utf-8")
        self.assertIn("RepositoriesMode.FAIL_ON_PROJECT_REPOS", settings_txt)
        # FINDING A8-2: google() is declared without mavenContent group scoping before mavenCentral()
        self.assertNotIn("mavenContent", settings_txt)

        app_gradle = APP_GRADLE.read_text(encoding="utf-8")
        self.assertIn("material3:1.5.0-alpha27", app_gradle)

        if SDK_DEPS.exists():
            deps_txt = SDK_DEPS.read_text(encoding="utf-8")
            libs = re.findall(r"maven_library\s*\{([^}]*)\}", deps_txt, re.S)
            self.assertGreaterEqual(len(libs), 100)
            self.assertIn('version: "1.5.0-alpha27"', deps_txt)

        # FINDING A8-2: not_a_lecturial_file/ is excluded only in local .git/info/exclude, NOT in .gitignore
        gitignore = GITIGNORE.read_text(encoding="utf-8")
        self.assertNotIn("not_a_lecturial_file", gitignore)
        if GIT_EXCLUDE.exists():
            exclude_txt = GIT_EXCLUDE.read_text(encoding="utf-8")
            self.assertIn("not_a_lecturial_file", exclude_txt)


@unittest.skipUnless(LIVE_ENABLED, "Set LECTURIAL_LIVE_API_AUDIT=1 for read-only live TLS/CORS checks")
class TestLiveTlsCertAndCorsAudit(unittest.TestCase):
    """A10: Passive read-only TLS 1.3, X.509 expiry, HSTS & CORS preflight checks."""

    def _endpoints(self) -> list[tuple[str, str]]:
        base = [
            ("api.github.com", "https://api.github.com/repos/neckmnull/Lecturial-2/releases/latest"),
            ("schedule.siriusuniversity.ru", "https://schedule.siriusuniversity.ru/"),
            ("lks.siriusuniversity.ru", "https://lks.siriusuniversity.ru/login"),
            (
                "login.microsoftonline.com",
                "https://login.microsoftonline.com/common/v2.0/.well-known/openid-configuration",
            ),
            ("arduradiokot.github.io", "https://arduradiokot.github.io/"),
        ]
        return base + _public_hosts_from_sect()

    def test_a10_all_external_hosts_negotiate_modern_tls_with_valid_non_expiring_certs(self) -> None:
        ctx = ssl.create_default_context()
        now_utc = datetime.datetime.now(datetime.timezone.utc)
        for host, _ in self._endpoints():
            with self.subTest(host=host):
                with socket.create_connection((host, 443), timeout=10) as sock:
                    with ctx.wrap_socket(sock, server_hostname=host) as ssock:
                        version = ssock.version()
                        cert = ssock.getpeercert()
                self.assertIn(version, ("TLSv1.3", "TLSv1.2"))
                self.assertIsNotNone(cert)
                assert cert is not None
                not_after = email.utils.parsedate_to_datetime(str(cert["notAfter"]))
                if not_after.tzinfo is None:
                    not_after = not_after.replace(tzinfo=datetime.timezone.utc)
                remaining_days = (not_after - now_utc).days
                self.assertGreater(
                    remaining_days,
                    14,
                    f"Certificate for {host} expires in {remaining_days} days",
                )

    def test_a10_no_endpoint_allows_credentialed_cross_origin_from_untrusted_origin(self) -> None:
        for host, url in self._endpoints():
            with self.subTest(host=host):
                req = urllib.request.Request(
                    url,
                    method="OPTIONS",
                    headers={
                        "Origin": "https://evil.example",
                        "Access-Control-Request-Method": "POST",
                        "Access-Control-Request-Headers": "authorization,apikey,content-type",
                        "User-Agent": "Lecturial-Security-Audit",
                    },
                )
                try:
                    with urllib.request.urlopen(req, timeout=10) as resp:
                        hdrs = {k.lower(): v for k, v in resp.headers.items()}
                except urllib.error.HTTPError as err:
                    hdrs = {k.lower(): v for k, v in err.headers.items()}

                acac = (hdrs.get("access-control-allow-credentials") or "").lower()
                acao = (hdrs.get("access-control-allow-origin") or "").lower()
                self.assertFalse(
                    acac == "true" and acao in ("*", "https://evil.example"),
                    f"Credentialed cross-origin reflection detected on {host}: ACAO={acao} ACAC={acac}",
                )

    def test_a10_live_github_latest_release_publishes_sha256_digest_on_apk(self) -> None:
        req = urllib.request.Request(
            "https://api.github.com/repos/neckmnull/Lecturial-2/releases/latest",
            headers={
                "Accept": "application/vnd.github+json",
                "User-Agent": "Lecturial-Security-Audit",
            },
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            rel = json.loads(resp.read().decode("utf-8"))
        apks = [a for a in rel.get("assets", []) if str(a.get("name", "")).lower().endswith(".apk")]
        self.assertGreaterEqual(len(apks), 1)
        digest = str(apks[0].get("digest", ""))
        self.assertRegex(digest, r"^sha256:[0-9a-f]{64}$")


if __name__ == "__main__":
    unittest.main()
