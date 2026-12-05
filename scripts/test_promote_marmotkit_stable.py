"""Network-free regression tests for scripts/promote_marmotkit_stable.py."""

from __future__ import annotations

import datetime
import json
from pathlib import Path
import tempfile
import types
import unittest
from unittest.mock import patch

from scripts import prepare_marmotkit_artifact as artifact
from scripts import promote_marmotkit_stable as promote


RC_SHA = "1" * 40
STABLE_SHA = "2" * 40
META_SHA = "3" * 40
STAGING_SHA = "4" * 40
BUNDLE_SHA = "a" * 64
CHECKSUM_SHA = "b" * 64


def sample_rc_lock() -> str:
    return (
        "schema=1\n"
        "source=marmot-protocol/mdk\n"
        f"mdk-sha={RC_SHA}\n"
        f"mdk-short-sha={RC_SHA[:8]}\n"
        "mdk-branch=canary\n"
        "features=otlp-export,product-analytics-export\n"
        "artifact-id=0.20.0-rc.4\n"
        "artifact-tag=marmotkit-v0.20.0-rc.4\n"
        "artifact-url=https://github.com/marmot-protocol/mdk/releases/download/marmotkit-v0.20.0-rc.4/marmotkit-android-0.20.0-rc.4.zip\n"
        f"artifact-sha256={'c' * 64}\n"
        "archive-root=marmotkit-android-0.20.0-rc.4\n"
        "manifest-schema=mdk-android-v1\n"
        "workspace-version=0.20.0-dev\n"
        "android-api=26\n"
        "api-type-count=10\n"
        "api-checksum-count=10\n"
        "api-helper-declaration-count=5\n"
    )


def sample_stable_metadata(promoted_from: str = "0.20.0-rc.4", source_sha: str = RC_SHA) -> dict:
    tag = "marmotkit-v0.20.0"
    base = f"https://github.com/marmot-protocol/mdk/releases/download/{tag}"
    return {
        "schema": 2,
        "channel": "stable",
        "version": "0.20.0",
        "release_sha": STABLE_SHA,
        "source_sha": source_sha,
        "promoted_from_rc": promoted_from,
        "tracks": {
            "marmotkit": {
                "tag": tag,
                "assets": [
                    {"name": "marmotkit-android-0.20.0.zip", "url": f"{base}/marmotkit-android-0.20.0.zip", "sha256": BUNDLE_SHA, "size": 100},
                    {"name": "marmotkit-android-0.20.0.zip.sha256", "url": f"{base}/marmotkit-android-0.20.0.zip.sha256", "sha256": CHECKSUM_SHA, "size": 90},
                ],
            }
        },
    }


def make_stable_pin(staging_pin: dict[str, str]) -> dict[str, str]:
    return {
        **staging_pin,
        "mdk-sha": STABLE_SHA,
        "mdk-short-sha": STABLE_SHA[:8],
        "mdk-branch": "master",
        "artifact-id": "0.20.0",
        "artifact-tag": "marmotkit-v0.20.0",
        "artifact-url": "https://github.com/marmot-protocol/mdk/releases/download/marmotkit-v0.20.0/marmotkit-android-0.20.0.zip",
        "artifact-sha256": BUNDLE_SHA,
        "archive-root": "marmotkit-android-0.20.0",
        "workspace-version": "0.20.0",
    }


class PromoteMarmotkitStableTest(unittest.TestCase):
    def test_parse_stable_release_validates_schema_and_assets(self):
        parsed = promote.parse_stable_release(sample_stable_metadata())
        self.assertEqual(parsed["version"], "0.20.0")
        self.assertEqual(parsed["tag"], "marmotkit-v0.20.0")
        self.assertEqual(parsed["promoted_from_rc"], "0.20.0-rc.4")

        bad = sample_stable_metadata()
        bad["channel"] = "rc"
        with self.assertRaisesRegex(artifact.PreparationError, "schema-2 Stable"):
            promote.parse_stable_release(bad)

    def test_explicit_staging_tag_must_match_develop_merge_base(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            other_sha = "5" * 40
            staging_pin = artifact.parse_lock_text(sample_rc_lock(), root / promote.LOCK_PATH)

            def fake_git(_root, *args):
                if args == ("merge-base", "HEAD", "refs/remotes/origin/develop"):
                    return STAGING_SHA
                if args == ("rev-parse", "--verify", "refs/tags/staging/2026.11.28-other^{commit}"):
                    return other_sha
                if args == ("rev-parse", "--verify", "refs/tags/staging/2026.11.28-1910^{commit}"):
                    return STAGING_SHA
                raise AssertionError(f"Unexpected git args: {args}")

            with patch.object(promote.promotion, "git", side_effect=fake_git), \
                 patch.object(promote.promotion, "read_staging_pin", return_value=staging_pin):
                with self.assertRaisesRegex(artifact.PreparationError, "not develop merge-base"):
                    promote.resolve_staging_bookmark(
                        root, "0.20.0-rc.4", "staging/2026.11.28-other", create_staging_tag=False
                    )
                tag, commit, pin, needs_new = promote.resolve_staging_bookmark(
                    root, "0.20.0-rc.4", "staging/2026.11.28-1910", create_staging_tag=False
                )
            self.assertEqual((tag, commit, pin["artifact-id"], needs_new),
                             ("staging/2026.11.28-1910", STAGING_SHA, "0.20.0-rc.4", False))

    def test_new_staging_tag_uses_the_nightly_name_and_the_commit_only_when_the_day_is_taken(self):
        instant = datetime.datetime(2026, 12, 4, 23, 30, tzinfo=datetime.timezone.utc)

        class FrozenDatetime(datetime.datetime):
            @classmethod
            def now(cls, tz=None):
                # Local time is already the next day here, so only a UTC read yields 2026.12.04.
                return instant.astimezone(tz) if tz else (instant + datetime.timedelta(hours=12)).replace(tzinfo=None)

        clock = types.SimpleNamespace(datetime=FrozenDatetime, timezone=datetime.timezone, date=datetime.date)
        day = "staging/2026.12.04"
        for existing, expected in (("", day), (day, f"{day}-{STAGING_SHA[:7]}")):
            with self.subTest(existing=existing), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                staging_pin = artifact.parse_lock_text(sample_rc_lock(), root / promote.LOCK_PATH)

                def fake_git(_root, *args, existing=existing):
                    if args == ("merge-base", "HEAD", "refs/remotes/origin/develop"):
                        return STAGING_SHA
                    if args == ("tag", "--points-at", STAGING_SHA, "staging/*"):
                        return ""
                    if args == ("tag", "--list", day):
                        return existing
                    raise AssertionError(f"Unexpected git args: {args}")

                with patch.object(promote.promotion, "git", side_effect=fake_git), \
                     patch.object(promote, "_read_commit_rc_pin", return_value=staging_pin), \
                     patch.object(promote, "dt", clock):
                    tag, commit, _, needs_new = promote.resolve_staging_bookmark(
                        root, "0.20.0-rc.4", None, create_staging_tag=True
                    )
                self.assertEqual((tag, commit, needs_new), (expected, STAGING_SHA, True))

    def test_promote_refuses_apply_on_develop_and_mismatched_rc(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            lock = root / promote.LOCK_PATH
            lock.parent.mkdir(parents=True)
            lock.write_text(sample_rc_lock(), encoding="utf-8")

            with patch.object(promote.promotion, "git", return_value="develop"):
                with self.assertRaisesRegex(artifact.PreparationError, "never pin Stable on develop"):
                    promote.promote(root, staging_tag="staging/2026.11.28-1910", meta_commit=META_SHA,
                                    create_staging_tag=False, apply=True)

            staging_pin = artifact.parse_lock_text(sample_rc_lock(), lock)
            with patch.object(promote.promotion, "git", return_value="release/2026.12.1") as git_mock, \
                 patch.object(promote, "resolve_staging_bookmark", return_value=("staging/2026.11.28-1910", STAGING_SHA, staging_pin, True)), \
                 patch.object(promote.promotion, "read_stable_metadata", return_value=sample_stable_metadata(promoted_from="0.20.0-rc.5")):
                with self.assertRaisesRegex(artifact.PreparationError, "was promoted from 0.20.0-rc.5"):
                    promote.promote(root, staging_tag=None, meta_commit=META_SHA,
                                    create_staging_tag=True, apply=True)
            # Tag must never be created when promotion validation fails.
            self.assertEqual(git_mock.call_count, 1)

    def test_preview_mode_does_not_create_staging_tag_or_modify_lock(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            lock = root / promote.LOCK_PATH
            lock.parent.mkdir(parents=True)
            original = sample_rc_lock()
            lock.write_text(original, encoding="utf-8")
            staging_pin = artifact.parse_lock_text(original, lock)
            stable_pin = make_stable_pin(staging_pin)

            with patch.object(promote.promotion, "git", return_value="release/2026.12.1") as git_mock, \
                 patch.object(promote, "resolve_staging_bookmark", return_value=("staging/2026.12.01-4444444", STAGING_SHA, staging_pin, True)), \
                 patch.object(promote.promotion, "read_stable_metadata", return_value=sample_stable_metadata()), \
                 patch.object(promote.promotion, "verify_staging_archive"), \
                 patch.object(promote, "build_stable_lock", return_value=stable_pin), \
                 patch.object(promote.promotion, "verify_promotion"):
                promote.promote(root, staging_tag=None, meta_commit=META_SHA,
                                create_staging_tag=True, apply=False)

            self.assertEqual(git_mock.call_count, 1)
            self.assertEqual(lock.read_text(encoding="utf-8"), original)
            self.assertFalse((root / promote.PROMOTION_PATH).exists())

    def test_promote_apply_writes_files_and_rolls_back_lock_if_record_replace_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            lock = root / promote.LOCK_PATH
            lock.parent.mkdir(parents=True)
            original = sample_rc_lock()
            lock.write_text(original, encoding="utf-8")
            staging_pin = artifact.parse_lock_text(original, lock)
            stable_pin = make_stable_pin(staging_pin)

            # Simulate STABLE_PROMOTION.json being a directory so the second os.replace fails.
            (root / promote.PROMOTION_PATH).mkdir()
            with patch.object(promote.promotion, "git", return_value="release/2026.12.1"), \
                 patch.object(promote, "resolve_staging_bookmark", return_value=("staging/2026.11.28-1910", STAGING_SHA, staging_pin, False)), \
                 patch.object(promote.promotion, "read_stable_metadata", return_value=sample_stable_metadata()), \
                 patch.object(promote.promotion, "verify_staging_archive"), \
                 patch.object(promote, "build_stable_lock", return_value=stable_pin), \
                 patch.object(promote.promotion, "verify_promotion"):
                with self.assertRaises(OSError):
                    promote.promote(root, staging_tag="staging/2026.11.28-1910", meta_commit=META_SHA,
                                    create_staging_tag=False, apply=True)
            # Lock must have been restored to its original RC contents so retry works.
            self.assertEqual(lock.read_text(encoding="utf-8"), original)

            # Remove the blocking directory and confirm the retry succeeds cleanly.
            (root / promote.PROMOTION_PATH).rmdir()
            with patch.object(promote.promotion, "git", return_value="release/2026.12.1"), \
                 patch.object(promote, "resolve_staging_bookmark", return_value=("staging/2026.11.28-1910", STAGING_SHA, staging_pin, False)), \
                 patch.object(promote.promotion, "read_stable_metadata", return_value=sample_stable_metadata()), \
                 patch.object(promote.promotion, "verify_staging_archive"), \
                 patch.object(promote, "build_stable_lock", return_value=stable_pin), \
                 patch.object(promote.promotion, "verify_promotion"):
                promote.promote(root, staging_tag="staging/2026.11.28-1910", meta_commit=META_SHA,
                                create_staging_tag=False, apply=True)

            written_pin = artifact.parse_lock_text(lock.read_text(encoding="utf-8"), lock)
            self.assertEqual(written_pin["artifact-id"], "0.20.0")
            self.assertEqual(written_pin["mdk-branch"], "master")
            promo = json.loads((root / promote.PROMOTION_PATH).read_text(encoding="utf-8"))
            self.assertEqual(promo, {
                "staging_tag": "staging/2026.11.28-1910",
                "staging_commit": STAGING_SHA,
                "mdk_meta_commit": META_SHA,
            })


if __name__ == "__main__":
    unittest.main()
