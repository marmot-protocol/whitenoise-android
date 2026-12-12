"""Network-free regression tests for scripts/tag_release.py."""

from __future__ import annotations

from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from scripts import prepare_marmotkit_artifact as artifact
from scripts import release_bundle as bundle
from scripts import tag_release

DIGEST = "d" * 64


def init_repo(root: Path, *, version_name: str = "2026.12.1", version_code: int = 28, marmot_id: str = "0.20.0") -> str:
    def run(*args: str) -> str:
        return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()

    run("init", "-b", "master")
    run("config", "user.name", "Test")
    run("config", "user.email", "test@example.com")
    run("config", "commit.gpgsign", "false")
    run("config", "tag.gpgsign", "false")
    (root / "app/src/main/marmotkit").mkdir(parents=True)
    (root / "app/build.gradle.kts").write_text(
        f'versionCode = {version_code}\nversionName = "{version_name}"\n',
        encoding="utf-8",
    )
    tag = f"marmotkit-v{marmot_id}"
    archive = f"marmotkit-android-{marmot_id}"
    (root / "app/src/main/marmotkit/MARMOT_VERSION").write_text(
        "schema=1\n"
        "source=marmot-protocol/mdk\n"
        f"mdk-sha={'1' * 40}\n"
        "mdk-short-sha=11111111\n"
        "mdk-branch=master\n"
        "features=otlp-export,product-analytics-export\n"
        f"artifact-id={marmot_id}\n"
        f"artifact-tag={tag}\n"
        f"artifact-url=https://github.com/marmot-protocol/mdk/releases/download/{tag}/{archive}.zip\n"
        f"artifact-sha256={'a' * 64}\n"
        f"archive-root={archive}\n"
        "manifest-schema=mdk-android-v1\n"
        f"workspace-version={marmot_id}\n"
        "android-api=26\n"
        "api-type-count=10\n"
        "api-checksum-count=10\n"
        "api-helper-declaration-count=5\n",
        encoding="utf-8",
    )
    run("add", ".")
    run("commit", "-m", "release")
    return run("rev-parse", "HEAD")


class TagReleaseTest(unittest.TestCase):
    def test_creates_annotated_v_tag_after_verifying_bundle_and_repro_against_head(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sha = init_repo(root)
            verified = ({"versionCode": 28}, sha, "2026.12.1", "999", 1, DIGEST)
            with patch.object(tag_release, "resolve_remote_master", return_value=sha), \
                 patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None), \
                 patch.object(tag_release.bundle, "verify_candidate_bundle", return_value=verified), \
                 patch.object(tag_release.bundle, "verify_repro_passed", return_value={"id": 888}) as repro_mock, \
                 patch.object(tag_release.android_ci, "require_green") as green:
                tag = tag_release.create_release_tag(
                    root, build_run_id="999", manifest_sha256=DIGEST, build_attempt="1"
                )
            repro_mock.assert_called_once_with(sha)
            green.assert_called_once_with("master", sha)
            self.assertEqual(tag, "v2026.12.1")
            peeled = subprocess.check_output(
                ["git", "-C", str(root), "rev-parse", "refs/tags/v2026.12.1^{commit}"], text=True
            ).strip()
            self.assertEqual(peeled, sha)
            annotation = subprocess.check_output(
                ["git", "-C", str(root), "tag", "-l", "--format=%(contents)", "v2026.12.1"], text=True
            )
            self.assertIn("Production build: 999, attempt 1", annotation)
            self.assertIn(f"Manifest SHA-256: {DIGEST}", annotation)
            self.assertIn("Reproducible verify: 888", annotation)
            with patch.object(bundle, "ROOT", root):
                self.assertEqual(bundle.read_tag_candidate("v2026.12.1", require_local=True), ("999", DIGEST, 1))

    def test_rejects_mismatched_build_commit_bad_digest_or_missing_repro_without_creating_tag(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sha = init_repo(root)
            wrong_commit = ({"versionCode": 28}, "b" * 40, "2026.12.1", "999", 1, DIGEST)
            with patch.object(tag_release, "resolve_remote_master", return_value=sha), \
                 patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None), \
                 patch.object(tag_release.bundle, "verify_candidate_bundle", return_value=wrong_commit):
                with self.assertRaisesRegex(ValueError, "not HEAD"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)
            # Confirm no local tag was created on failure.
            tags = subprocess.check_output(["git", "-C", str(root), "tag", "-l"], text=True).strip()
            self.assertEqual(tags, "")

            with patch.object(tag_release, "resolve_remote_master", return_value=sha), \
                 patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None), \
                 patch.object(tag_release.bundle, "verify_candidate_bundle", side_effect=ValueError("Manifest does not match")):
                with self.assertRaisesRegex(ValueError, "Manifest does not match"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)
            tags = subprocess.check_output(["git", "-C", str(root), "tag", "-l"], text=True).strip()
            self.assertEqual(tags, "")

            verified = ({"versionCode": 28}, sha, "2026.12.1", "999", 1, DIGEST)
            with patch.object(tag_release, "resolve_remote_master", return_value=sha), \
                 patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None), \
                 patch.object(tag_release.bundle, "verify_candidate_bundle", return_value=verified), \
                 patch.object(tag_release.bundle, "verify_repro_passed", side_effect=ValueError("No successful Android Reproducible Release Verify")):
                with self.assertRaisesRegex(ValueError, "Reproducible Release Verify"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)
            tags = subprocess.check_output(["git", "-C", str(root), "tag", "-l"], text=True).strip()
            self.assertEqual(tags, "")

    def test_red_android_ci_rejects_an_otherwise_qualified_release_tag(self):
        """An existing green build and repro proof cannot override red exact-source Android CI."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sha = init_repo(root)
            verified = ({"versionCode": 28}, sha, "2026.12.1", "999", 1, DIGEST)
            with patch.object(tag_release, "resolve_remote_master", return_value=sha), \
                 patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None), \
                 patch.object(tag_release.bundle, "verify_candidate_bundle", return_value=verified), \
                 patch.object(tag_release.bundle, "verify_repro_passed", return_value={"id": 888}), \
                 patch.object(tag_release.android_ci, "require_green", side_effect=ValueError("Full Android CI is red")):
                with self.assertRaisesRegex(ValueError, "Full Android CI is red"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)
            tags = subprocess.check_output(["git", "-C", str(root), "tag", "-l"], text=True).strip()
            self.assertEqual(tags, "")

    def test_rejects_bad_identity_rc_pin_stale_master_dirty_tree_and_existing_tag(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sha = init_repo(root, marmot_id="0.20.0-rc.4")
            with self.assertRaisesRegex(ValueError, "Invalid --build-run-id"):
                tag_release.create_release_tag(root, build_run_id="abc", manifest_sha256=DIGEST)
            with self.assertRaisesRegex(ValueError, "Invalid --manifest-sha256"):
                tag_release.create_release_tag(root, build_run_id="999", manifest_sha256="short")
            with patch.object(tag_release, "resolve_remote_master", return_value=sha), \
                 patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None):
                with self.assertRaisesRegex(artifact.PreparationError, "final X.Y.Z"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sha = init_repo(root)
            with patch.object(tag_release, "resolve_remote_master", return_value="b" * 40):
                with self.assertRaisesRegex(ValueError, "live origin/master"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)

            (root / "dirty.txt").write_text("x", encoding="utf-8")
            with patch.object(tag_release, "resolve_remote_master", return_value=sha):
                with self.assertRaisesRegex(ValueError, "clean"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)
            (root / "dirty.txt").unlink()

            with patch.object(tag_release, "resolve_remote_master", return_value=sha), \
                 patch.object(tag_release.bundle, "resolve_remote_tag", return_value=sha):
                with self.assertRaisesRegex(ValueError, "already exists"):
                    tag_release.create_release_tag(root, build_run_id="999", manifest_sha256=DIGEST)


if __name__ == "__main__":
    unittest.main()
