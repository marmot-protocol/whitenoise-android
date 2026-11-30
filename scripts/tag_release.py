#!/usr/bin/env python3
"""Create an immutable annotated vYYYY.MM.DD release tag pinned to a verified master build."""

from __future__ import annotations

import argparse
from pathlib import Path
import re
import subprocess
import sys

if __package__:
    from . import check_marmotkit_release_channel as channel
    from . import release_bundle as bundle
else:
    import check_marmotkit_release_channel as channel
    import release_bundle as bundle


ROOT = Path(__file__).resolve().parent.parent


def git(root: Path, *args: str) -> str:
    return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()


def read_gradle_identity(root: Path) -> tuple[str, int]:
    gradle = (root / "app/build.gradle.kts").read_text(encoding="utf-8")
    names = re.findall(r'versionName = "([^"]+)"', gradle)
    codes = re.findall(r'versionCode = (\d+)', gradle)
    bundle.require(len(names) == 1 and len(codes) == 1, "Could not read versionName/versionCode from app/build.gradle.kts")
    bundle.validate_version(names[0])
    return names[0], int(codes[0])


def resolve_remote_master(root: Path) -> str:
    line = git(root, "ls-remote", "origin", "refs/heads/master")
    parts = line.split()
    bundle.require(len(parts) >= 2 and bool(re.fullmatch(r"[0-9a-f]{40}", parts[0])), "Could not resolve origin/master")
    return parts[0]


def build_tag_message(
    version: str,
    version_code: int,
    marmot_version: str,
    commit: str,
    *,
    build_run_id: str,
    manifest_sha256: str,
    build_attempt: str | None,
    repro_run_id: str | None,
) -> str:
    build_line = f"Production build: {build_run_id}"
    if build_attempt:
        build_line += f", attempt {build_attempt}"
    lines = [
        f"White Noise Android {version} (versionCode {version_code})",
        "",
        f"Qualified production candidate on master {commit}.",
        f"MarmotKit: {marmot_version} (Stable)",
        build_line,
        f"Manifest SHA-256: {manifest_sha256}",
    ]
    if repro_run_id:
        lines.append(f"Reproducible verify: {repro_run_id}")
    lines.append("")
    lines.append("Distribute the reviewed CI artifacts without rebuilding.")
    return "\n".join(lines) + "\n"


def create_release_tag(
    root: Path,
    *,
    build_run_id: str,
    manifest_sha256: str,
    build_attempt: str | None = None,
    repro_run_id: str | None = None,
) -> str:
    bundle.require(bool(re.fullmatch(r"[1-9][0-9]*", build_run_id)), "Invalid --build-run-id")
    bundle.require(bool(re.fullmatch(r"[0-9a-f]{64}", manifest_sha256)), "Invalid --manifest-sha256")
    if build_attempt is not None:
        bundle.require(bool(re.fullmatch(r"[1-9][0-9]*", build_attempt)), "Invalid --build-attempt")

    status = git(root, "status", "--porcelain")
    bundle.require(not status, "Working tree must be clean before tagging a release")

    head = git(root, "rev-parse", "HEAD")
    master_tip = resolve_remote_master(root)
    bundle.require(head == master_tip, f"HEAD ({head[:9]}) is not live origin/master ({master_tip[:9]}); fetch and checkout master")

    pin = channel.check_stable_pin(root / channel.LOCK)
    version, version_code = read_gradle_identity(root)

    tag = f"v{version}"
    remote_base = bundle.resolve_remote_tag(tag)
    if remote_base is not None:
        raise ValueError(
            f"Release tag {tag} already exists on origin ({remote_base[:9]}); "
            "bump versionName and versionCode for a replacement release"
        )

    # Verify the pinned CI build and manifest digest match HEAD before creating an immutable tag.
    manifest, source, _, _, verified_attempt, _ = bundle.verify_candidate_bundle(
        build_run_id, manifest_sha256, version, expected_attempt=build_attempt
    )
    bundle.require(
        source == head,
        f"Build {build_run_id} was built from {source[:9]}, not HEAD ({head[:9]})",
    )
    bundle.require(
        manifest["versionCode"] == version_code,
        f"Build {build_run_id} has versionCode {manifest['versionCode']}, expected {version_code}",
    )

    message = build_tag_message(
        version,
        version_code,
        pin["artifact-id"],
        head,
        build_run_id=build_run_id,
        manifest_sha256=manifest_sha256,
        build_attempt=str(verified_attempt),
        repro_run_id=repro_run_id,
    )
    git(root, "tag", "-a", tag, head, "-m", message)
    print(f"Created annotated release tag {tag} at {head[:9]} (build {build_run_id}/{verified_attempt}).")
    print(f"Push when ready to publish GitHub Release: git push origin {tag}")
    return tag


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-run-id", required=True, help="Qualified Android Production Build run ID")
    parser.add_argument("--manifest-sha256", required=True, help="Reviewed release-manifest.json SHA-256")
    parser.add_argument("--build-attempt", help="Optional producer run attempt number")
    parser.add_argument("--repro-run-id", help="Optional Android Reproducible Release Verify run ID")
    args = parser.parse_args()
    try:
        create_release_tag(
            ROOT,
            build_run_id=args.build_run_id,
            manifest_sha256=args.manifest_sha256,
            build_attempt=args.build_attempt,
            repro_run_id=args.repro_run_id,
        )
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"error: release tagging failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
