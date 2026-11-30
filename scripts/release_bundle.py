#!/usr/bin/env python3
"""Verify and retrieve an approved CI release bundle; never build or publish to stores."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent.parent
REPOSITORY = "marmot-protocol/whitenoise-android"
BUILD_WORKFLOW = ".github/workflows/android-production-release.yml"
REPRO_WORKFLOW = ".github/workflows/android-repro-verify.yml"
VERSION_RE = re.compile(r"20\d{2}\.\d{1,2}\.\d{1,2}")
RELEASE_TAG_RE = re.compile(r"^v(20\d{2}\.\d{1,2}\.\d{1,2})(?:-build\.([1-9]\d*))?$")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def command(*args):
    return subprocess.check_output(args, cwd=ROOT)


def api(path):
    return json.loads(command("gh", "api", f"repos/{REPOSITORY}/{path}"))


def properties(path=None):
    """Read the shared release policy; reject ambiguous or incomplete entries."""
    result = {}
    for line in (path or ROOT / "config/android-release.properties").read_text().splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key, separator, value = stripped.partition("=")
        key, value = key.strip(), value.strip()
        require(separator and re.fullmatch(r"[A-Z][A-Z0-9_]*", key) and value, "Invalid release property")
        require(key not in result, f"Duplicate release property: {key}")
        result[key] = value
    return result


def validate_version(version):
    require(bool(VERSION_RE.fullmatch(version)), "Invalid release version")


def parse_release_tag(tag_name):
    match = RELEASE_TAG_RE.fullmatch(tag_name)
    require(match is not None, f"Invalid release tag: {tag_name}")
    version, build = match.groups()
    return version, int(build) if build is not None else None


def resolve_remote_tag(tag_name):
    parse_release_tag(tag_name)
    tag = f"refs/tags/{tag_name}"
    refs = command("git", "ls-remote", "origin", tag, tag + "^{}").decode().splitlines()
    targets = dict(line.split()[::-1] for line in refs)
    return targets.get(tag + "^{}", targets.get(tag))


def check_tag(source, version, tag_name=None):
    validate_version(version)
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    resolved_tag = tag_name or f"v{version}"
    tag_version, _ = parse_release_tag(resolved_tag)
    require(tag_version == version, "Release tag version differs from candidate version")
    actual = resolve_remote_tag(resolved_tag)
    require(actual is None or actual == source, "Release tag already points to a different source commit; choose a new version")
    return resolved_tag


def validate_run(run, run_id=None):
    if run_id is not None:
        require(str(run["id"]) == run_id, "Build run ID mismatch")
    require(run["repository"]["full_name"] == REPOSITORY and
            run["head_repository"]["full_name"] == REPOSITORY, "Build must belong to this repository")
    require(run["path"] == BUILD_WORKFLOW, "Run is not the production build workflow")
    require(run["event"] in ("workflow_dispatch", "push") and run["head_branch"] == "master",
            "Only master production builds may be distributed")
    require(run["status"] == "completed" and run["conclusion"] == "success", "Build run must have completed successfully")
    require(re.fullmatch(r"[0-9a-f]{40}", run["head_sha"]), "Invalid build source")


def verify_repro_passed(source):
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    runs = api(f"actions/runs?head_sha={source}&status=completed&per_page=100").get("workflow_runs", [])
    matches = [
        run for run in runs
        if run.get("path") == REPRO_WORKFLOW
        and run.get("conclusion") == "success"
        and run.get("head_sha") == source
        and run.get("repository", {}).get("full_name") == REPOSITORY
        and run.get("head_repository", {}).get("full_name") == REPOSITORY
        and run.get("event") in ("push", "workflow_dispatch", "merge_group")
    ]
    require(bool(matches), f"No passing Android Reproducible Release Verify run found for {source}")
    return matches[0]


def verify_bundle(directory, expected_digest, version, source, run_id, attempt, policy):
    validate_version(version)
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    require(re.fullmatch(r"[0-9a-f]{64}", expected_digest), "Provide the reviewed manifest SHA-256")
    manifest_path = directory / "release-manifest.json"
    require(manifest_path.is_file() and not manifest_path.is_symlink(), "Missing regular manifest file")
    require(sha256(manifest_path) == expected_digest, "Manifest does not match the reviewed SHA-256")
    manifest = json.loads(manifest_path.read_text())
    require(manifest.get("schemaVersion") == 2, "Unsupported release manifest")
    require(manifest.get("sourceCommit") == source and manifest.get("versionName") == version, "Release source/version mismatch")
    require(manifest.get("buildRunId") == run_id and manifest.get("buildRunAttempt") == str(attempt), "Build run/attempt mismatch")
    require(manifest.get("worktreeDirty") is False and
            manifest.get("productionRuntimeConfigurationComplete") is True and
            manifest.get("missingProductionRuntimeConfiguration") == [], "Rehearsal or incomplete bundle cannot be distributed")
    for field, key in (("applicationId", "APPLICATION_ID"), ("appSigningCertificateSha256", "APP_SIGNING_SHA256"),
                       ("playUploadCertificateSha256", "PLAY_UPLOAD_SHA256")):
        require(manifest.get(field) == policy[key], f"Release policy mismatch: {field}")
    require(isinstance(manifest.get("zspVersion"), str) and
            re.fullmatch(r"\d+\.\d+\.\d+", manifest["zspVersion"]), "Invalid producer ZSP version")
    require(type(manifest.get("versionCode")) is int and manifest["versionCode"] > 0, "Invalid version code")
    expected_files = {f"whitenoise-android-{version}-arm64-v8a.apk", f"whitenoise-android-{version}-play.aab",
                      f"mapping-{version}-play.txt", f"mapping-{version}-zapstore.txt",
                      "release-notes-en-US.txt", f"store-assets-{version}.zip"}
    require(set(manifest["files"]) == expected_files, "Release payload file set is incorrect")
    require({p.name for p in directory.iterdir()} == expected_files | {"release-manifest.json", "checksums-sha256.txt"},
            "Unexpected or missing bundle files")
    for name, info in manifest["files"].items():
        path = directory / name
        require(path.is_file() and not path.is_symlink(), "Bundle payload must be regular files")
        require(path.stat().st_size > 0 and path.stat().st_size == info["bytes"] and sha256(path) == info["sha256"],
                f"Artifact digest/size mismatch: {name}")
    checksums = directory / "checksums-sha256.txt"
    require(checksums.is_file() and not checksums.is_symlink(), "Invalid checksum file")
    expected_checksums = {f"{sha256(directory / name)}  ./{name}" for name in expected_files | {"release-manifest.json"}}
    require(set(checksums.read_text().splitlines()) == expected_checksums, "Checksum inventory mismatch")
    return manifest


def extract_flat_archive(archive, directory):
    with zipfile.ZipFile(archive) as z:
        names = z.namelist()
        require(len(names) == len(set(names)), "Duplicate artifact ZIP entries")
        require(all(re.fullmatch(r"[A-Za-z0-9_.-]+", name) and name not in (".", "..") for name in names),
                "Artifact ZIP must contain only top-level files")
        # Explicit writes never restore ZIP symlinks or external paths.
        for name in names:
            with z.open(name) as incoming, (directory / name).open("wb") as outgoing:
                shutil.copyfileobj(incoming, outgoing)


def verify_source_metadata(directory, manifest):
    source = manifest["sourceCommit"]
    # This records the producer's tooling, not today's publication client.
    # A publisher upgrade must not invalidate or rewrite immutable candidates.
    source_policy = command("git", "show", f"{source}:config/android-release.properties").decode()
    require(re.findall(r"^ZSP_VERSION=(.+)$", source_policy, re.MULTILINE) == [manifest["zspVersion"]],
            "Producer ZSP version differs from its source commit")
    gradle = command("git", "show", f"{source}:app/build.gradle.kts").decode()
    for pattern, value in ((r'versionName = "([^"]+)"', manifest["versionName"]),
                           (r'versionCode = (\d+)', str(manifest["versionCode"])),
                           (r'applicationId = "([^"]+)"', manifest["applicationId"])):
        require(re.findall(pattern, gradle) == [value], "Bundle identity differs from its source commit")
    source_files = command("git", "ls-tree", "-r", "--name-only", source, "--",
                           "zapstore.yaml", "fastlane/metadata/android/en-US").decode().splitlines()
    with zipfile.ZipFile(directory / f"store-assets-{manifest['versionName']}.zip") as z:
        files = [i.filename for i in z.infolist() if not i.is_dir()]
        require(len(files) == len(set(files)) and set(files) == set(source_files), "Listing archive differs from the source inventory")
        for name in files:
            require(z.read(name) == command("git", "show", f"{source}:{name}"), "Listing archive differs from reviewed source")
    notes = command("git", "show", f"{source}:fastlane/metadata/android/en-US/changelogs/{manifest['versionCode']}.txt")
    require((directory / "release-notes-en-US.txt").read_bytes() == notes, "Release notes differ from source")


def _source_version_info(source):
    gradle = command("git", "show", f"{source}:app/build.gradle.kts").decode()
    names = re.findall(r'versionName = "([^"]+)"', gradle)
    codes = re.findall(r'versionCode = (\d+)', gradle)
    require(len(names) == 1 and len(codes) == 1, f"Could not read canonical version from {source}")
    validate_version(names[0])
    return names[0], int(codes[0])


def resolve_production_run(source):
    """Find the unique passing master production build with an unexpired bundle for source."""
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    command("git", "merge-base", "--is-ancestor", source, "origin/master")
    runs = api(f"actions/runs?head_sha={source}&branch=master&status=completed&per_page=100").get("workflow_runs", [])
    candidates = []
    for run in runs:
        try:
            validate_run(run)
        except ValueError:
            continue
        run_id = str(run["id"])
        artifact_name = f"android-production-{source}-{run_id}-{run['run_attempt']}"
        artifacts = api(f"actions/runs/{run_id}/artifacts?per_page=100").get("artifacts", [])
        matches = [a for a in artifacts if a["name"] == artifact_name and not a["expired"]]
        if len(matches) == 1:
            candidates.append((run, matches[0]))
    require(len(candidates) > 0, f"No unexpired successful Android Production Build found for {source}")
    if len(candidates) > 1:
        ids = ", ".join(str(run["id"]) for run, _ in candidates)
        raise ValueError(f"Multiple unexpired Android Production Builds exist for {source} ({ids}); specify --run-id and --manifest-sha256")
    return candidates[0]


def fetch(args):
    explicit_run = bool(args.run_id)
    explicit_digest = bool(args.manifest_sha256)
    require(explicit_run == explicit_digest, "Provide both --run-id and --manifest-sha256, or omit both to auto-resolve")

    tag_name = getattr(args, "tag", None) or None
    expected_build = None
    version = args.version or None
    source_hint = getattr(args, "source", None) or None

    if tag_name:
        tag_version, expected_build = parse_release_tag(tag_name)
        if version:
            require(version == tag_version, "Tag version differs from --version")
        version = tag_version
        tag_commit = resolve_remote_tag(tag_name)
        require(tag_commit is not None, f"Release tag {tag_name} does not exist on origin")
        if source_hint:
            require(source_hint == tag_commit, f"Tag {tag_name} points to {tag_commit}, not {source_hint}")
        source_hint = tag_commit

    if explicit_run:
        require(re.fullmatch(r"[1-9][0-9]*", args.run_id), "Invalid run ID")
        require(bool(version), "Provide --version or --tag")
        run = api(f"actions/runs/{args.run_id}")
        validate_run(run, args.run_id)
        source = run["head_sha"]
        if source_hint:
            require(source == source_hint, "Build run source commit does not match requested source/tag")
        command("git", "merge-base", "--is-ancestor", source, "origin/master")
        artifact_name = f"android-production-{source}-{args.run_id}-{run['run_attempt']}"
        artifacts = api(f"actions/runs/{args.run_id}/artifacts?per_page=100")
        matches = [a for a in artifacts["artifacts"] if a["name"] == artifact_name and not a["expired"]]
        require(len(matches) == 1, "Expected exactly one unexpired artifact for this build attempt")
        artifact_entry = matches[0]
        run_id = args.run_id
    else:
        if not source_hint:
            if version:
                validate_version(version)
                source_hint = resolve_remote_tag(f"v{version}")
            if not source_hint:
                source_hint = command("git", "rev-parse", "origin/master").decode().strip()
        source = source_hint
        source_version, source_code = _source_version_info(source)
        if version:
            require(source_version == version, f"Source {source} has versionName {source_version}, expected {version}")
        else:
            version = source_version
        if expected_build is not None:
            require(source_code == expected_build, f"Source {source} has versionCode {source_code}, tag requires {expected_build}")
        run, artifact_entry = resolve_production_run(source)
        run_id = str(run["id"])

    check_tag(source, version, tag_name=tag_name)
    directory = args.directory.resolve()
    require(not directory.exists(), "Output directory already exists; use a fresh destination")
    directory.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=directory.parent) as temp:
        temp = Path(temp)
        archive = temp / "artifact.zip"
        with archive.open("wb") as output:
            subprocess.run(["gh", "api", f"repos/{REPOSITORY}/actions/artifacts/{artifact_entry['id']}/zip"],
                           cwd=ROOT, stdout=output, check=True)
        extracted = temp / "bundle"
        extracted.mkdir()
        extract_flat_archive(archive, extracted)
        manifest_path = extracted / "release-manifest.json"
        require(manifest_path.is_file() and not manifest_path.is_symlink(), "Missing regular manifest file")
        digest = args.manifest_sha256 if explicit_digest else sha256(manifest_path)
        manifest = verify_bundle(extracted, digest, version, source,
                                 run_id, run["run_attempt"], properties())
        verify_source_metadata(extracted, manifest)
        if expected_build is not None:
            require(manifest["versionCode"] == expected_build, "Bundle versionCode differs from release tag")
        shutil.move(extracted, directory)
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            output.write(f"source={source}\nversion={version}\nbuild_run_id={run_id}\nmanifest_sha256={digest}\n")
    print(f"Verified {version}, code {manifest['versionCode']}, source {source}, build {run_id}/{run['run_attempt']}")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as output:
            output.write(f"Reviewed candidate: `{version}` / code `{manifest['versionCode']}`\n\n"
                         f"Source: `{source}`; build: `{run_id}/{run['run_attempt']}`\n\n"
                         f"Manifest SHA-256: `{digest}`\n")


def _stage_public_release_files(directory, public, version):
    for name in (f"whitenoise-android-{version}-arm64-v8a.apk", "release-manifest.json"):
        shutil.copyfile(directory / name, public / name)
    (public / "checksums-sha256.txt").write_text("".join(
        f"{sha256(path)}  ./{path.name}\n" for path in sorted(public.iterdir())))
    return {path.name: path for path in public.iterdir()}


def _verify_existing_draft(release, source, files):
    require(release["draft"], "Refusing to modify a published GitHub release")
    require(release["target_commitish"] == source, "Draft target differs from source")
    for asset in release["assets"]:
        require(asset["name"] in files, "Unexpected draft asset")
        with tempfile.TemporaryFile() as stream:
            subprocess.run(["gh", "api", "-H", "Accept: application/octet-stream",
                            f"repos/{REPOSITORY}/releases/assets/{asset['id']}"], stdout=stream, check=True)
            stream.seek(0)
            require(hashlib.file_digest(stream, "sha256").hexdigest() == sha256(files[asset["name"]]),
                    "Existing draft contains another candidate's bytes")


def github_draft(args):
    # fetch has already verified this directory in the same job. Refuse edits of
    # another candidate's draft, including a previous build of the same source.
    manifest = json.loads((args.directory / "release-manifest.json").read_text())
    version, source = manifest["versionName"], manifest["sourceCommit"]
    tag = check_tag(source, version, tag_name=getattr(args, "tag", None) or None)
    releases = json.loads(command("gh", "api", "--paginate", "--slurp",
                                 f"repos/{REPOSITORY}/releases?per_page=100"))
    existing = [r for page in releases for r in page if r["tag_name"] == tag]
    require(len(existing) <= 1, "Ambiguous release")
    # The reviewed bundle is larger than the public download surface. Preserve
    # its manifest for provenance, but keep Play and store inputs in CI artifacts.
    with tempfile.TemporaryDirectory() as temporary:
        files = _stage_public_release_files(args.directory, Path(temporary), version)
        if existing:
            _verify_existing_draft(existing[0], source, files)
            command("gh", "release", "upload", tag, "--repo", REPOSITORY, "--clobber",
                    *map(str, sorted(files.values())))
        else:
            command("gh", "release", "create", tag, "--repo", REPOSITORY, "--draft", "--target", source,
                    "--title", f"White Noise Android {version}", "--notes-file", str(args.directory / "release-notes-en-US.txt"),
                    *map(str, sorted(files.values())))
    print(f"GitHub draft prepared: {tag}. It has not been published.")


def github_release(args):
    """Publish a GitHub Release for an immutable v* tag on master after Repro Verify."""
    manifest = json.loads((args.directory / "release-manifest.json").read_text())
    version, source = manifest["versionName"], manifest["sourceCommit"]
    tag = check_tag(source, version, tag_name=getattr(args, "tag", None) or None)
    tag_commit = resolve_remote_tag(tag)
    require(tag_commit == source, f"Release tag {tag} must already exist on origin pointing to {source}")
    repro = verify_repro_passed(source)
    releases = json.loads(command("gh", "api", "--paginate", "--slurp",
                                 f"repos/{REPOSITORY}/releases?per_page=100"))
    existing = [r for page in releases for r in page if r["tag_name"] == tag]
    require(len(existing) <= 1, "Ambiguous release")
    with tempfile.TemporaryDirectory() as temporary:
        files = _stage_public_release_files(args.directory, Path(temporary), version)
        if existing:
            _verify_existing_draft(existing[0], source, files)
            command("gh", "release", "upload", tag, "--repo", REPOSITORY, "--clobber",
                    *map(str, sorted(files.values())))
            command("gh", "release", "edit", tag, "--repo", REPOSITORY, "--draft=false")
        else:
            command("gh", "release", "create", tag, "--repo", REPOSITORY, "--verify-tag",
                    "--title", f"White Noise Android {version}", "--notes-file", str(args.directory / "release-notes-en-US.txt"),
                    *map(str, sorted(files.values())))
    print(f"GitHub release published: {tag} (repro run {repro['id']}).")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    property_command = sub.add_parser("property", help="Read one release policy value for shell tooling")
    property_command.add_argument("name")
    check = sub.add_parser("check-tag")
    check.add_argument("--source", required=True)
    check.add_argument("--version", required=True)
    check.add_argument("--tag")
    download = sub.add_parser("fetch")
    download.add_argument("--run-id", default="")
    download.add_argument("--version", default="")
    download.add_argument("--manifest-sha256", default="")
    download.add_argument("--tag", default="")
    download.add_argument("--source", default="")
    download.add_argument("--directory", type=Path, default=ROOT / "build/production-release")
    draft = sub.add_parser("github-draft")
    draft.add_argument("--tag", default="")
    draft.add_argument("--directory", type=Path, default=ROOT / "build/production-release")
    publish = sub.add_parser("github-release")
    publish.add_argument("--tag", default="")
    publish.add_argument("--directory", type=Path, default=ROOT / "build/production-release")
    args = parser.parse_args()
    if args.command == "property":
        policy = properties()
        require(args.name in policy, f"Unknown release property: {args.name}")
        print(policy[args.name])
    elif args.command == "check-tag":
        check_tag(args.source, args.version, tag_name=args.tag)
    elif args.command == "fetch":
        fetch(args)
    elif args.command == "github-draft":
        github_draft(args)
    else:
        github_release(args)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        raise SystemExit(f"Release verification failed: {error}")
