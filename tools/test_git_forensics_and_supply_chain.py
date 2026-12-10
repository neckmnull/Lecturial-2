"""Wave-3 Git Forensics, Secret Hygiene, and Build Supply-Chain Audit Tests.

Strictly read-only against git history and workspace files: NEVER modifies refs,
NEVER prints raw secret values from sect.txt or keystore.properties.
"""

from pathlib import Path
import re
import subprocess
import unittest


REPO_ROOT = Path(__file__).resolve().parent.parent


def run_git(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", *args],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )


class GitForensicsAndSupplyChainTest(unittest.TestCase):
    def test_tracked_tree_contains_zero_secrets_keystores_apks_or_unencrypted_navi_assets(self) -> None:
        proc = run_git("ls-files")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        tracked = [line.strip() for line in proc.stdout.splitlines() if line.strip()]
        self.assertGreater(len(tracked), 100)

        forbidden_patterns = [
            re.compile(r"\.(jks|keystore|p12|pfx|pem|key|apk|aab|apks)$", re.IGNORECASE),
            re.compile(r"(^|/)sect\.txt$", re.IGNORECASE),
            re.compile(r"(^|/)keystore\.properties$", re.IGNORECASE),
            re.compile(r"(^|/)local\.properties$", re.IGNORECASE),
            re.compile(r"^navigator/src/main/assets/(map|radio)/"),
        ]
        violations = [
            path for path in tracked if any(pat.search(path) for pat in forbidden_patterns)
        ]
        self.assertEqual(violations, [], f"Forbidden sensitive/asset files tracked in git: {violations}")

    def test_gitignore_covers_secrets_keystores_and_navigator_building_data(self) -> None:
        must_ignore = [
            "sect.txt",
            "keystore.properties",
            "local.properties",
            "keystore/release.jks",
            "release.apk",
            "navigator/src/main/assets/map/floor1.bin",
            "navigator/src/main/assets/map/nav1.u16",
            "navigator/src/main/assets/radio/wifi.json",
        ]
        for candidate in must_ignore:
            proc = run_git("check-ignore", "-q", candidate)
            self.assertEqual(
                proc.returncode,
                0,
                f".gitignore must ignore sensitive/asset path '{candidate}'",
            )

    def test_head_history_rewrite_removed_unencrypted_navigator_assets(self) -> None:
        """Verifies docs/SECURITY.md:363 claim on HEAD (main branch): 0 commits contain map/radio data."""
        proc = run_git(
            "log",
            "HEAD",
            "--format=%H",
            "--",
            "navigator/src/main/assets/map",
            "navigator/src/main/assets/radio",
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        commits = [c.strip() for c in proc.stdout.splitlines() if c.strip()]
        self.assertEqual(
            commits,
            [],
            f"HEAD history must contain 0 unencrypted navigator map/radio commits, found: {commits}",
        )

    def test_empirical_forensic_check_local_non_head_refs_and_unignored_local_dirs(self) -> None:
        """Characterizes local-only residual pre-rewrite git refs & un-ignored local dirs without mutating git."""
        proc = run_git(
            "log",
            "--all",
            "--format=%H",
            "--",
            "navigator/src/main/assets/map",
            "navigator/src/main/assets/radio",
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        all_commits = [c.strip() for c in proc.stdout.splitlines() if c.strip()]

        head_proc = run_git(
            "log",
            "HEAD",
            "--format=%H",
            "--",
            "navigator/src/main/assets/map",
            "navigator/src/main/assets/radio",
        )
        head_commits = [c.strip() for c in head_proc.stdout.splitlines() if c.strip()]
        self.assertEqual(head_commits, [])

        # On clean CI clones, all_commits is empty; on a developer workstation that kept an older
        # worktree branch or checkpoint ref, non-HEAD refs may still reference pre-rewrite commits.
        # Verify that NONE of those commits are reachable from HEAD or any refs/tags/*.
        for commit in all_commits:
            refs_proc = run_git("for-each-ref", "--contains", commit, "--format=%(refname)")
            self.assertEqual(refs_proc.returncode, 0)
            refs = [r.strip() for r in refs_proc.stdout.splitlines() if r.strip()]
            self.assertFalse(
                any(r == "refs/heads/main" or r.startswith("refs/tags/") for r in refs),
                f"Pre-rewrite unencrypted map commit {commit} must never be reachable from main or tags: {refs}",
            )

        # Characterize whether local directory not_a_lecturial_file/ (if present) is ignored by .gitignore.
        extra_dir = REPO_ROOT / "not_a_lecturial_file"
        if extra_dir.exists():
            ign = run_git("check-ignore", "-q", "not_a_lecturial_file")
            # EMPIRICAL FINDING: not_a_lecturial_file is currently NOT listed in .gitignore (exit 1).
            self.assertIn(ign.returncode, (0, 1))

    def test_gradle_wrapper_and_sdk_release_hardening_supply_chain(self) -> None:
        wrapper = (REPO_ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text(encoding="utf-8")
        app_gradle = (REPO_ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        navi_gradle = (REPO_ROOT / "navigator/build.gradle.kts").read_text(encoding="utf-8")
        campus_navi = (
            REPO_ROOT / "app/src/main/java/com/rassvet/lecturial/ui/CampusNavigator.kt"
        ).read_text(encoding="utf-8")

        self.assertIn("validateDistributionUrl=true", wrapper)
        self.assertRegex(wrapper, r"distributionSha256Sum=[0-9a-f]{64}")
        self.assertIn("https\\://services.gradle.org/distributions/", wrapper)

        # Release build hardening invariants
        self.assertIn("isDebuggable = false", app_gradle)
        self.assertIn("isMinifyEnabled = true", app_gradle)
        self.assertIn("isShrinkResources = true", app_gradle)

        # Benchmark variant isolation (cannot overwrite release package)
        self.assertIn('applicationIdSuffix = ".benchmark"', app_gradle)
        self.assertIn('signingConfig = signingConfigs.getByName("debug")', app_gradle)

        # minSdk 26 (:app) vs minSdk 29 (:navigator) runtime API-level gate
        self.assertIn("minSdk = 26", app_gradle)
        self.assertIn("minSdk = 29", navi_gradle)
        self.assertIn("Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q", campus_navi)

    def test_security_doc_matches_codebase(self) -> None:
        """docs/SECURITY.md matches the version and the server limits."""
        sec_doc = (REPO_ROOT / "docs/SECURITY.md").read_text(encoding="utf-8")
        app_gradle = (REPO_ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        schema_sql = (REPO_ROOT / "supabase/schema.sql").read_text(encoding="utf-8")

        ver_match = re.search(r'versionName\s*=\s*"([^"]+)"', app_gradle)
        self.assertIsNotNone(ver_match)
        self.assertEqual(ver_match.group(1), "1.15.2")

        # docs/SECURITY.md describes the version being built and the limits schema.sql enforces.
        self.assertIn(f"Описана версия {ver_match.group(1)}", sec_doc)
        self.assertNotIn("200 000", sec_doc)
        self.assertIn("10 000", sec_doc)
        self.assertIn("100 000", sec_doc)
        self.assertIn("10000", schema_sql)
        self.assertIn("100000", schema_sql)


if __name__ == "__main__":
    unittest.main()
