"""Network-free regression tests for scripts/tag_release.py."""

from __future__ import annotations

from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from scripts import tag_release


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
    sha = run("rev-parse", "HEAD")
    run("update-ref", "refs/remotes/origin/master", sha)
    return sha


class TagReleaseTest(unittest.TestCase):
    def test_creates_annotated_v_tag_on_clean_stable_master(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sha = init_repo(root)
            with patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None):
                tag = tag_release.create_release_tag(
                    root, rebuild=False, push=False, build_run_id="999", repro_run_id="888"
                )
            self.assertEqual(tag, "v2026.12.1")
            peeled = subprocess.check_output(
                ["git", "-C", str(root), "rev-parse", "refs/tags/v2026.12.1^{commit}"], text=True
            ).strip()
            self.assertEqual(peeled, sha)
            msg = subprocess.check_output(
                ["git", "-C", str(root), "tag", "-l", "--format=%(contents)", "v2026.12.1"], text=True
            )
            self.assertIn("Production build: 999", msg)
            self.assertIn("Reproducible verify: 888", msg)

    def test_rejects_rc_pin_dirty_tree_and_existing_remote_tag(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            init_repo(root, marmot_id="0.20.0-rc.4")
            with patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None):
                with self.assertRaises(Exception):
                    tag_release.create_release_tag(
                        root, rebuild=False, push=False, build_run_id=None, repro_run_id=None
                    )

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sha = init_repo(root)
            (root / "dirty.txt").write_text("x", encoding="utf-8")
            with patch.object(tag_release.bundle, "resolve_remote_tag", return_value=None):
                with self.assertRaisesRegex(ValueError, "clean"):
                    tag_release.create_release_tag(
                        root, rebuild=False, push=False, build_run_id=None, repro_run_id=None
                    )
            (root / "dirty.txt").unlink()
            with patch.object(tag_release.bundle, "resolve_remote_tag", return_value=sha):
                with self.assertRaisesRegex(ValueError, "already exists"):
                    tag_release.create_release_tag(
                        root, rebuild=False, push=False, build_run_id=None, repro_run_id=None
                    )

    def test_rebuild_creates_build_suffixed_tag_when_base_tag_points_elsewhere(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            init_repo(root, version_name="2026.12.1", version_code=29)
            other = "b" * 40
            with patch.object(tag_release.bundle, "resolve_remote_tag", side_effect=[other, None]):
                tag = tag_release.create_release_tag(
                    root, rebuild=True, push=False, build_run_id=None, repro_run_id=None
                )
            self.assertEqual(tag, "v2026.12.1-build.29")


if __name__ == "__main__":
    unittest.main()
