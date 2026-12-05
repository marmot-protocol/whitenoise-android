#!/usr/bin/env python3
"""Promote the pinned MarmotKit RC to MDK's verified Stable release for master."""

from __future__ import annotations

import argparse
import datetime as dt
import difflib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

if __package__:
    from . import check_marmotkit_release_channel as channel
    from . import check_marmotkit_stable_promotion as promotion
    from . import prepare_marmotkit_artifact as artifact
    from . import sync_marmotkit_rc as rc_sync
else:
    import check_marmotkit_release_channel as channel
    import check_marmotkit_stable_promotion as promotion
    import prepare_marmotkit_artifact as artifact
    import sync_marmotkit_rc as rc_sync


ROOT = Path(__file__).resolve().parent.parent
LOCK_PATH = channel.LOCK
PROMOTION_PATH = promotion.PROMOTION
FULL_SHA = re.compile(r"[0-9a-f]{40}")


def latest_rc_meta_commit(work: Path) -> str:
    """Resolve MDK's current rc-meta commit SHA."""
    ref = work / "rc-meta.json"
    artifact.download(rc_sync.RC_META_REF_URL, ref)
    commit = artifact.read_json_object(ref.read_bytes(), "rc-meta commit").get("sha")
    if not isinstance(commit, str) or not FULL_SHA.fullmatch(commit):
        raise artifact.PreparationError("rc-meta commit must be a lowercase full Git SHA")
    return commit


def parse_stable_release(metadata: dict) -> dict[str, object]:
    """Validate MDK's schema-2 Stable metadata and extract its Android ZIP asset."""
    if not isinstance(metadata, dict) or metadata.get("schema") != 2 or metadata.get("channel") != "stable":
        raise artifact.PreparationError("expected schema-2 Stable rc-meta")
    version = metadata.get("version")
    if not isinstance(version, str) or not channel.STABLE_VERSION.fullmatch(version):
        raise artifact.PreparationError("Stable rc-meta version must be a formal X.Y.Z release")
    release_sha = metadata.get("release_sha")
    source_sha = metadata.get("source_sha")
    promoted_from = metadata.get("promoted_from_rc")
    if not isinstance(release_sha, str) or not FULL_SHA.fullmatch(release_sha):
        raise artifact.PreparationError("Stable rc-meta release_sha must be a full Git SHA")
    if not isinstance(source_sha, str) or not FULL_SHA.fullmatch(source_sha):
        raise artifact.PreparationError("Stable rc-meta source_sha must be a full Git SHA")
    if not isinstance(promoted_from, str) or not rc_sync.RC_VERSION.fullmatch(promoted_from):
        raise artifact.PreparationError("Stable rc-meta promoted_from_rc must be a SemVer RC")
    tag = f"marmotkit-v{version}"
    archive_root = f"marmotkit-android-{version}"
    track = metadata.get("tracks", {}).get("marmotkit", {})
    if not isinstance(track, dict) or track.get("tag") != tag or not isinstance(track.get("assets"), list):
        raise artifact.PreparationError(f"Stable rc-meta must include the {tag} MarmotKit track")
    bundle = rc_sync.parse_asset(
        track["assets"], tag, f"{archive_root}.zip", artifact.MAX_ARCHIVE_DOWNLOAD_BYTES
    )
    checksum = rc_sync.parse_asset(
        track["assets"], tag, f"{archive_root}.zip.sha256", 4096
    )
    return {
        "version": version,
        "release_sha": release_sha,
        "source_sha": source_sha,
        "promoted_from_rc": promoted_from,
        "tag": tag,
        "archive_root": archive_root,
        "bundle": bundle,
        "checksum": checksum,
    }


def build_stable_lock(stable: dict[str, object], current: dict[str, str], work: Path) -> dict[str, str]:
    """Download and verify the Stable Android ZIP and build the updated MARMOT_VERSION pin."""
    version = str(stable["version"])
    release_sha = str(stable["release_sha"])
    tag = str(stable["tag"])
    archive_root = str(stable["archive_root"])
    bundle: rc_sync.ReleaseAsset = stable["bundle"]  # type: ignore[assignment]
    checksum: rc_sync.ReleaseAsset = stable["checksum"]  # type: ignore[assignment]

    pin = {
        **current,
        "mdk-sha": release_sha,
        "mdk-short-sha": release_sha[:8],
        "mdk-branch": "master",
        "artifact-id": version,
        "artifact-tag": tag,
        "artifact-url": bundle.url,
        "artifact-sha256": bundle.sha256,
        "archive-root": archive_root,
    }
    archive_path = work / f"{archive_root}.zip"
    checksum_path = work / f"{archive_path.name}.sha256"
    checksum.download_verified(checksum_path)
    entries = checksum_path.read_text(encoding="ascii").split()
    if len(entries) != 2 or entries[0] != bundle.sha256 or entries[1].removeprefix("*") != archive_path.name:
        raise artifact.PreparationError("published Stable Android ZIP checksum disagrees with rc-meta")
    bundle.download_verified(archive_path)

    kotlin_root = work / "kotlin-api"
    with zipfile.ZipFile(archive_path) as archive:
        files = artifact.safe_archive_files(archive, archive_root)
        manifest = artifact.read_manifest(archive, files["manifest.json"])
        workspace_version = manifest.get("workspace_version")
        if not isinstance(workspace_version, str) or not rc_sync.WORKSPACE_VERSION.fullmatch(workspace_version):
            raise artifact.PreparationError("invalid workspace_version in the Stable Android artifact manifest")
        pin["workspace-version"] = workspace_version
        for relative in artifact.KOTLIN_FILES:
            target = kotlin_root / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(files[relative]))
    types, helpers, checksums = artifact.read_api_declarations(kotlin_root)
    pin["api-type-count"] = str(len(types))
    pin["api-helper-declaration-count"] = str(len(helpers))
    pin["api-checksum-count"] = str(len(checksums))
    if not helpers:
        raise artifact.PreparationError("generated Stable Kotlin contains no helper API declarations")
    artifact.extract_atomically(archive_path, work / "verified", pin)
    return pin


def _read_commit_rc_pin(root: Path, commit: str, expected_rc: str) -> dict[str, str]:
    pin = artifact.parse_lock_text(promotion.git(root, "show", f"{commit}:{LOCK_PATH.as_posix()}"), LOCK_PATH)
    if pin["artifact-id"] != expected_rc:
        raise artifact.PreparationError(
            f"develop commit {commit[:9]} pins {pin['artifact-id']}, not {expected_rc}"
        )
    return pin


def resolve_staging_bookmark(
    root: Path,
    expected_rc: str,
    staging_tag: str | None,
    *,
    create_staging_tag: bool,
) -> tuple[str, str, dict[str, str], bool]:
    """Find or plan a staging/* bookmark tag at the release branch's origin/develop base."""
    base_commit = promotion.git(root, "merge-base", "HEAD", "refs/remotes/origin/develop").strip()
    if staging_tag:
        commit = promotion.git(root, "rev-parse", "--verify", f"refs/tags/{staging_tag}^{{commit}}").strip()
        if commit != base_commit:
            raise artifact.PreparationError(
                f"staging tag {staging_tag} points to {commit[:9]}, not develop merge-base {base_commit[:9]}"
            )
        pin = promotion.read_staging_pin(root, {"staging_tag": staging_tag, "staging_commit": commit})
        if pin["artifact-id"] != expected_rc:
            raise artifact.PreparationError(
                f"staging tag {staging_tag} pins {pin['artifact-id']}, not {expected_rc}"
            )
        return staging_tag, commit, pin, False

    tags = [
        line.strip()
        for line in promotion.git(root, "tag", "--points-at", base_commit, "staging/*").splitlines()
        if line.strip()
    ]
    for candidate in sorted(tags, reverse=True):
        try:
            pin = promotion.read_staging_pin(root, {"staging_tag": candidate, "staging_commit": base_commit})
        except artifact.PreparationError:
            continue
        if pin["artifact-id"] == expected_rc:
            return candidate, base_commit, pin, False

    # The nightly's name (staging/YYYY.MM.DD, UTC); a day already tagged gets the commit as a suffix.
    day = f"staging/{dt.datetime.now(dt.timezone.utc):%Y.%m.%d}"
    suggested = f"{day}-{base_commit[:7]}" if promotion.git(root, "tag", "--list", day).strip() else day
    if create_staging_tag:
        # Validate the untagged develop commit's RC pin before planning any tag creation.
        pin = _read_commit_rc_pin(root, base_commit, expected_rc)
        return suggested, base_commit, pin, True

    raise artifact.PreparationError(
        f"no staging/* tag points to develop commit {base_commit[:9]} ({expected_rc}); "
        f"pass --staging-tag <tag> or --create-staging-tag to create {suggested}"
    )


def promote(
    root: Path,
    *,
    staging_tag: str | None,
    meta_commit: str | None,
    create_staging_tag: bool,
    apply: bool,
) -> None:
    """Preview or apply the verified Stable MarmotKit promotion on a release branch."""
    branch = promotion.git(root, "branch", "--show-current").strip()
    if apply and branch in ("", "develop"):
        raise artifact.PreparationError("cut a release/YYYY.MM.DD branch before running --apply; never pin Stable on develop")
    lock = root / LOCK_PATH
    original = lock.read_bytes()
    current = artifact.parse_lock_text(original.decode("utf-8"), lock)
    current_rc = current["artifact-id"]
    if not rc_sync.RC_VERSION.fullmatch(current_rc):
        raise artifact.PreparationError(f"current pin {current_rc} is not a SemVer RC; nothing to promote")

    resolved_tag, staging_commit, staging_pin, needs_new_tag = resolve_staging_bookmark(
        root, current_rc, staging_tag, create_staging_tag=create_staging_tag
    )

    with tempfile.TemporaryDirectory(prefix="marmotkit-stable-") as directory:
        work = Path(directory)
        resolved_meta = meta_commit or latest_rc_meta_commit(work)
        metadata = promotion.read_stable_metadata(resolved_meta)
        stable = parse_stable_release(metadata)
        if stable["promoted_from_rc"] != current_rc or stable["source_sha"] != current["mdk-sha"]:
            raise artifact.PreparationError(
                f"MDK Stable {stable['version']} was promoted from {stable['promoted_from_rc']} "
                f"({str(stable['source_sha'])[:8]}), not pinned RC {current_rc} ({current['mdk-sha'][:8]})"
            )
        promotion.verify_staging_archive(staging_pin, resolved_meta)
        stable_pin = build_stable_lock(stable, current, work)
        promotion.verify_promotion(staging_pin, stable_pin, metadata)

    candidate_lock = "".join(f"{key}={value}\n" for key, value in stable_pin.items())
    promotion_record = json.dumps(
        {
            "staging_tag": resolved_tag,
            "staging_commit": staging_commit,
            "mdk_meta_commit": resolved_meta,
        },
        indent=2,
    ) + "\n"

    print(f"Verified Stable promotion: {current_rc} → {stable_pin['artifact-id']} via {resolved_tag}")
    if not apply:
        if needs_new_tag:
            print(f"Will create staging bookmark tag {resolved_tag} at {staging_commit[:9]} when run with --apply.")
        print("".join(difflib.unified_diff(
            original.decode("utf-8").splitlines(keepends=True),
            candidate_lock.splitlines(keepends=True),
            fromfile=str(LOCK_PATH),
            tofile=f"{LOCK_PATH} ({stable_pin['artifact-id']})",
        )), end="")
        print(f"--- {PROMOTION_PATH}\n{promotion_record}", end="")
        print("Run again with --apply to write both files.")
        return

    if needs_new_tag:
        promotion.git(
            root,
            "tag",
            "-a",
            resolved_tag,
            staging_commit,
            "-m",
            f"Android staging bookmark for Stable promotion ({current_rc})",
        )
        print(f"Created local staging bookmark tag {resolved_tag} at {staging_commit[:9]}.")
        print(f"Push it before opening the release PR: git push origin {resolved_tag}")

    lock_mode = lock.stat().st_mode & 0o777
    with tempfile.TemporaryDirectory(prefix=".marmotkit-stable-", dir=lock.parent) as tmp_dir:
        tmp = Path(tmp_dir)
        pending_lock = tmp / lock.name
        pending_lock.write_text(candidate_lock, encoding="utf-8")
        pending_lock.chmod(lock_mode)
        pending_promo = tmp / PROMOTION_PATH.name
        pending_promo.write_text(promotion_record, encoding="utf-8")
        os.replace(pending_lock, lock)
        try:
            os.replace(pending_promo, root / PROMOTION_PATH)
        except OSError:
            rollback = tmp / f"{lock.name}.rollback"
            rollback.write_bytes(original)
            rollback.chmod(lock_mode)
            os.replace(rollback, lock)
            raise
    print(f"Updated {LOCK_PATH} and wrote {PROMOTION_PATH}.")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("staging_tag", nargs="?", help="Existing staging/* tag in origin/develop history")
    parser.add_argument("--meta-commit", help="Specific verified MDK rc-meta commit SHA (defaults to latest)")
    parser.add_argument(
        "--create-staging-tag",
        action="store_true",
        help="Create a local staging/YYYY.MM.DD bookmark (UTC; -<sha> if that day is tagged) on the develop merge-base with --apply",
    )
    parser.add_argument("--apply", action="store_true", help="Write MARMOT_VERSION and STABLE_PROMOTION.json")
    args = parser.parse_args()
    try:
        promote(
            ROOT,
            staging_tag=args.staging_tag,
            meta_commit=args.meta_commit,
            create_staging_tag=args.create_staging_tag,
            apply=args.apply,
        )
    except (artifact.PreparationError, OSError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        print(f"error: Stable MarmotKit promotion failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
