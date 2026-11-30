#!/usr/bin/env python3
"""Create an immutable annotated vYYYY.MM.DD release tag on a qualified master commit."""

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


def local_tag_exists(root: Path, tag: str) -> bool:
    return subprocess.run(
        ["git", "-C", str(root), "rev-parse", "--verify", f"refs/tags/{tag}"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    ).returncode == 0


def build_tag_message(
    version: str,
    version_code: int,
    marmot_version: str,
    commit: str,
    *,
    build_run_id: str | None,
    repro_run_id: str | None,
) -> str:
    lines = [
        f"White Noise Android {version} (versionCode {version_code})",
        "",
        f"Qualified production candidate on master {commit}.",
        f"MarmotKit: {marmot_version} (Stable)",
    ]
    if build_run_id:
        lines.append(f"Production build: {build_run_id}")
    if repro_run_id:
        lines.append(f"Reproducible verify: {repro_run_id}")
    lines.append("")
    lines.append("Distribute the reviewed CI artifacts without rebuilding.")
    return "\n".join(lines) + "\n"


def create_release_tag(
    root: Path,
    *,
    rebuild: bool,
    push: bool,
    build_run_id: str | None,
    repro_run_id: str | None,
) -> str:
    status = git(root, "status", "--porcelain")
    bundle.require(not status, "Working tree must be clean before tagging a release")

    head = git(root, "rev-parse", "HEAD")
    master_tip = git(root, "rev-parse", "refs/remotes/origin/master")
    bundle.require(
        subprocess.run(
            ["git", "-C", str(root), "merge-base", "--is-ancestor", head, "refs/remotes/origin/master"],
            stderr=subprocess.DEVNULL,
        ).returncode == 0,
        "Release tags must point to a commit in origin/master history",
    )
    bundle.require(head == master_tip, f"HEAD ({head[:9]}) is not origin/master ({master_tip[:9]}); fetch and checkout master")

    pin = channel.check_stable_pin(root / channel.LOCK)
    version, version_code = read_gradle_identity(root)

    base_tag = f"v{version}"
    remote_base = bundle.resolve_remote_tag(base_tag)
    if rebuild:
        bundle.require(
            remote_base is not None or local_tag_exists(root, base_tag),
            f"Use --rebuild only after {base_tag} already exists",
        )
        bundle.require(remote_base != head, f"{base_tag} already points to this commit; no rebuild tag needed")
        tag = f"{base_tag}-build.{version_code}"
        bundle.require(bundle.resolve_remote_tag(tag) is None, f"Release tag {tag} already exists on origin")
    else:
        if remote_base is not None:
            raise ValueError(
                f"Release tag {base_tag} already exists on origin ({remote_base[:9]}); "
                "bump versionCode and pass --rebuild or choose a new date"
            )
        tag = base_tag

    bundle.require(not local_tag_exists(root, tag), f"Local tag {tag} already exists; refusing to overwrite")

    message = build_tag_message(
        version,
        version_code,
        pin["artifact-id"],
        head,
        build_run_id=build_run_id,
        repro_run_id=repro_run_id,
    )
    git(root, "tag", "-a", tag, head, "-m", message)
    print(f"Created annotated release tag {tag} at {head[:9]}.")
    if push:
        git(root, "push", "origin", f"refs/tags/{tag}")
        print(f"Pushed {tag} to origin.")
    else:
        print(f"Push when ready to publish GitHub Release: git push origin {tag}")
    return tag


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rebuild", action="store_true", help="Create v<version>-build.<versionCode> for a same-day rebuild")
    parser.add_argument("--push", action="store_true", help="Push the new tag to origin immediately")
    parser.add_argument("--build-run-id", help="Optional Android Production Build run ID to record in the tag annotation")
    parser.add_argument("--repro-run-id", help="Optional Android Reproducible Release Verify run ID to record")
    args = parser.parse_args()
    try:
        create_release_tag(
            ROOT,
            rebuild=args.rebuild,
            push=args.push,
            build_run_id=args.build_run_id,
            repro_run_id=args.repro_run_id,
        )
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"error: release tagging failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
