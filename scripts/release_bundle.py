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
BUILD_WORKFLOW_FILE = "android-production-release.yml"
PRODUCER_JOB_NAME = "Build and verify release bundle"
REPRO_WORKFLOW = ".github/workflows/android-repro-verify.yml"
REPRO_WORKFLOW_FILE = "android-repro-verify.yml"
VERSION_RE = re.compile(r"20\d{2}\.\d{1,2}\.\d{1,2}")
RELEASE_TAG_RE = re.compile(r"^v(20\d{2}\.\d{1,2}\.\d{1,2})$")
TAG_BUILD_RE = re.compile(r"^Production build:\s*([1-9][0-9]*)(?:,\s*attempt\s+([1-9][0-9]*))?\s*$", re.MULTILINE)
TAG_MANIFEST_RE = re.compile(r"^Manifest SHA-256:\s*([0-9a-f]{64})\s*$", re.MULTILINE)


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
    return match.group(1)


def resolve_remote_tag(tag_name):
    parse_release_tag(tag_name)
    tag = f"refs/tags/{tag_name}"
    refs = command("git", "ls-remote", "origin", tag, tag + "^{}").decode().splitlines()
    targets = dict(line.split()[::-1] for line in refs)
    return targets.get(tag + "^{}", targets.get(tag))


def read_tag_candidate(tag_name, *, require_local=False):
    """Read pinned Production build / Manifest SHA-256 identity from an annotated v* release tag."""
    parse_release_tag(tag_name)
    try:
        command("git", "rev-parse", "--verify", f"refs/tags/{tag_name}")
    except subprocess.CalledProcessError:
        require(not require_local, f"Local tag {tag_name} is missing; run git fetch origin --tags before resolving")
        return None
    body = command("git", "tag", "-l", "--format=%(contents)", tag_name).decode()
    builds = TAG_BUILD_RE.findall(body)
    digests = TAG_MANIFEST_RE.findall(body)
    if not builds and not digests and not require_local:
        return None
    require(len(builds) == 1 and len(digests) == 1,
            f"Tag {tag_name} must specify exactly one Production build and one Manifest SHA-256")
    run_id, attempt = builds[0]
    return run_id, digests[0], int(attempt) if attempt else None


def check_tag(source, version):
    validate_version(version)
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    tag_name = f"v{version}"
    actual = resolve_remote_tag(tag_name)
    require(actual is None or actual == source, "Release tag already points to a different source commit; choose a new version")
    return tag_name


def enforce_tag_pin(version, run_id, manifest_sha256, *, attempt=None):
    """If remote v<version> exists, require the candidate to match its annotated tag pin."""
    validate_version(version)
    remote_tag_sha = resolve_remote_tag(f"v{version}")
    if remote_tag_sha is None:
        return None
    tag_run_id, tag_digest, tag_attempt = read_tag_candidate(f"v{version}", require_local=True)
    require(
        str(run_id) == tag_run_id and manifest_sha256 == tag_digest,
        f"Explicit build/manifest conflicts with release tag v{version} pin ({tag_run_id})",
    )
    if attempt is not None and tag_attempt is not None:
        require(int(attempt) == tag_attempt, f"Explicit attempt conflicts with release tag v{version} pin")
    return remote_tag_sha


def validate_run(run, run_id=None):
    """Verify run provenance; producer job completion is checked separately so Play retries stay valid."""
    if run_id is not None:
        require(str(run["id"]) == run_id, "Build run ID mismatch")
    require((run.get("repository") or {}).get("full_name") == REPOSITORY and
            (run.get("head_repository") or {}).get("full_name") == REPOSITORY, "Build must belong to this repository")
    require(run["path"] == BUILD_WORKFLOW, "Run is not the production build workflow")
    require(run["event"] in ("workflow_dispatch", "push") and run["head_branch"] == "master",
            "Only master production builds may be distributed")
    require(re.fullmatch(r"[0-9a-f]{40}", run["head_sha"]), "Invalid build source")


def resolve_producer_artifacts(run, expected_attempt=None):
    """Return all successful producer attempts with unexpired bundles for run (newest first)."""
    run_id = str(run["id"])
    source = run["head_sha"]
    jobs = api(f"actions/runs/{run_id}/jobs?filter=all&per_page=100").get("jobs", [])
    successful_attempts = sorted(
        {
            int(job["run_attempt"])
            for job in jobs
            if job.get("name") == PRODUCER_JOB_NAME
            and job.get("status") == "completed"
            and job.get("conclusion") == "success"
            and isinstance(job.get("run_attempt"), int)
            and job["run_attempt"] > 0
        },
        reverse=True,
    )
    if expected_attempt is not None:
        successful_attempts = [a for a in successful_attempts if a == expected_attempt]
    require(bool(successful_attempts), f"Producer job '{PRODUCER_JOB_NAME}' has not completed successfully for run {run_id}")
    artifacts = api(f"actions/runs/{run_id}/artifacts?per_page=100").get("artifacts", [])
    matched = []
    for attempt in successful_attempts:
        expected_name = f"android-production-{source}-{run_id}-{attempt}"
        hits = [a for a in artifacts if a["name"] == expected_name and not a["expired"]]
        if len(hits) == 1:
            matched.append((attempt, hits[0]))
    require(bool(matched), f"Expected an unexpired producer artifact for run {run_id}")
    return matched


def _is_qualifying_repro_run(run, source, *, require_completed=False):
    """Return True when run is a passing push/dispatch Reproducible Release Verify run for source in this repo."""
    return (
        isinstance(run, dict)
        and run.get("path") == REPRO_WORKFLOW
        and (not require_completed or run.get("status") == "completed")
        and run.get("conclusion") == "success"
        and run.get("head_sha") == source
        and (run.get("repository") or {}).get("full_name") == REPOSITORY
        and (run.get("head_repository") or {}).get("full_name") == REPOSITORY
        # Only push and workflow_dispatch runs execute both independent builds and byte comparison.
        and run.get("event") in ("push", "workflow_dispatch")
    )


def verify_repro_passed(source, *, expected_run_id=None):
    """Verify a qualifying Android Reproducible Release Verify run passed for source (or expected_run_id)."""
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    if expected_run_id is not None:
        expected = str(expected_run_id)
        require(re.fullmatch(r"[1-9][0-9]*", expected), "Invalid expected reproduction run ID")
        run = api(f"actions/runs/{expected}")
        require(
            str(run.get("id")) == expected and _is_qualifying_repro_run(run, source, require_completed=True),
            f"Pinned Android Reproducible Release Verify run {expected} does not qualify for {source}",
        )
        return run
    runs = api(
        f"actions/workflows/{REPRO_WORKFLOW_FILE}/runs?head_sha={source}&status=completed&per_page=100"
    ).get("workflow_runs", [])
    matches = [run for run in runs if _is_qualifying_repro_run(run, source)]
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


def _source_version_name(source):
    gradle = command("git", "show", f"{source}:app/build.gradle.kts").decode()
    names = re.findall(r'versionName = "([^"]+)"', gradle)
    require(len(names) == 1, f"Could not read canonical versionName from {source}")
    validate_version(names[0])
    return names[0]


def resolve_production_run(source):
    """Require a unique unexpired successful master production build when no explicit run is pinned."""
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    command("git", "merge-base", "--is-ancestor", source, "origin/master")
    runs = api(
        f"actions/workflows/{BUILD_WORKFLOW_FILE}/runs?head_sha={source}&branch=master&per_page=100"
    ).get("workflow_runs", [])
    candidates = []
    for run in runs:
        try:
            validate_run(run)
            attempts = resolve_producer_artifacts(run)
        except ValueError:
            continue
        for attempt, artifact_entry in attempts:
            candidates.append((run, attempt, artifact_entry))
    require(len(candidates) > 0, f"No unexpired successful Android Production Build found for {source}")
    if len(candidates) > 1:
        ids = ", ".join(f"{run['id']}/{attempt}" for run, attempt, _ in candidates)
        raise ValueError(
            f"Multiple unexpired Android Production Builds exist for {source} ({ids}); "
            "pin Production build and Manifest SHA-256 in the release tag or pass --run-id and --manifest-sha256"
        )
    return candidates[0]


def _download_and_verify_attempt(artifact_entry, temp, expected_digest, version, source, run_id, attempt):
    archive = temp / f"artifact-{attempt}.zip"
    with archive.open("wb") as output:
        subprocess.run(["gh", "api", f"repos/{REPOSITORY}/actions/artifacts/{artifact_entry['id']}/zip"],
                       cwd=ROOT, stdout=output, check=True)
    extracted = temp / f"bundle-{attempt}"
    extracted.mkdir()
    extract_flat_archive(archive, extracted)
    manifest_path = extracted / "release-manifest.json"
    require(manifest_path.is_file() and not manifest_path.is_symlink(), "Missing regular manifest file")
    digest = sha256(manifest_path)
    if expected_digest is not None and digest != expected_digest:
        return None
    manifest = verify_bundle(extracted, expected_digest or digest, version, source, run_id, attempt, properties())
    verify_source_metadata(extracted, manifest)
    return extracted, manifest, digest


def _resolve_and_download(args, directory, *, expected_attempt=None):
    explicit_run = bool(args.run_id)
    explicit_digest = bool(args.manifest_sha256)
    require(explicit_run == explicit_digest, "Provide both --run-id and --manifest-sha256, or omit both to auto-resolve")
    expected_source = getattr(args, "expected_source", "") or None
    expected_repro_run_id = getattr(args, "expected_repro_run_id", None)
    require_repro = bool(getattr(args, "require_repro", False)) or expected_repro_run_id is not None
    if expected_source is not None:
        require(re.fullmatch(r"[0-9a-f]{40}", expected_source), "Invalid expected source commit")
        require(explicit_run and explicit_digest, "Pinned --expected-source requires both --run-id and --manifest-sha256")
    if expected_repro_run_id is not None:
        require(re.fullmatch(r"[1-9][0-9]*", str(expected_repro_run_id)), "Invalid expected reproduction run ID")

    tag_name = getattr(args, "tag", None) or None
    version = args.version or None
    source_hint = None
    inferred_source_version = None
    pinned_run_id = args.run_id if explicit_run else None
    pinned_digest = args.manifest_sha256 if explicit_digest else None
    pinned_attempt = int(expected_attempt) if expected_attempt is not None else None
    tag_pin = None

    if tag_name:
        tag_version = parse_release_tag(tag_name)
        if version:
            require(version == tag_version, "Tag version differs from --version")
        version = tag_version
        source_hint = resolve_remote_tag(tag_name)
        require(source_hint is not None, f"Release tag {tag_name} does not exist on origin")
        tag_pin = read_tag_candidate(tag_name, require_local=True)
    else:
        if not version:
            require(not pinned_run_id, "Provide --version or --tag")
            source_hint = command("git", "rev-parse", "origin/master").decode().strip()
            version = _source_version_name(source_hint)
            inferred_source_version = (source_hint, version)
        else:
            validate_version(version)
        remote_tag_sha = resolve_remote_tag(f"v{version}")
        if remote_tag_sha is not None:
            source_hint = remote_tag_sha
            tag_pin = read_tag_candidate(f"v{version}", require_local=True)

    if tag_pin is not None:
        tag_run_id, tag_digest, tag_attempt = tag_pin
        if pinned_run_id is not None:
            require(
                pinned_run_id == tag_run_id and pinned_digest == tag_digest,
                f"Explicit build/manifest conflicts with release tag v{version} pin ({tag_run_id})",
            )
            if pinned_attempt is not None and tag_attempt is not None:
                require(pinned_attempt == tag_attempt, f"Explicit attempt conflicts with release tag v{version} pin")
        else:
            pinned_run_id, pinned_digest = tag_run_id, tag_digest
        if pinned_attempt is None:
            pinned_attempt = tag_attempt

    if pinned_run_id:
        require(re.fullmatch(r"[1-9][0-9]*", pinned_run_id), "Invalid run ID")
        require(bool(version), "Provide --version or --tag")
        run = api(f"actions/runs/{pinned_run_id}")
        validate_run(run, pinned_run_id)
        source = run["head_sha"]
        if expected_source is not None:
            require(source == expected_source, "Build run source commit does not match pinned source commit")
        if source_hint:
            require(source == source_hint, "Build run source commit does not match release tag")
        command("git", "merge-base", "--is-ancestor", source, "origin/master")
        attempts = resolve_producer_artifacts(run, expected_attempt=pinned_attempt)
        run_id = pinned_run_id
    else:
        if not source_hint:
            source_hint = command("git", "rev-parse", "origin/master").decode().strip()
        source = source_hint
        if inferred_source_version == (source, version):
            source_version = version
        else:
            source_version = _source_version_name(source)
        require(source_version == version, f"Source {source} has versionName {source_version}, expected {version}")
        run, attempt, artifact_entry = resolve_production_run(source)
        attempts = [(attempt, artifact_entry)]
        run_id = str(run["id"])

    check_tag(source, version)
    with tempfile.TemporaryDirectory(dir=directory.parent) as temp:
        temp = Path(temp)
        for attempt, artifact_entry in attempts:
            matched = _download_and_verify_attempt(
                artifact_entry, temp, pinned_digest, version, source, run_id, attempt
            )
            if matched is not None:
                extracted, manifest, digest = matched
                repro_run_id = (
                    str(verify_repro_passed(manifest["sourceCommit"], expected_run_id=expected_repro_run_id)["id"])
                    if require_repro
                    else None
                )
                shutil.move(extracted, directory)
                return manifest, source, version, run_id, attempt, digest, repro_run_id
    raise ValueError("Manifest does not match the reviewed SHA-256")


def _emit_candidate_outputs(manifest, source, version, run_id, attempt, digest, repro_run_id=None):
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            output.write(f"source={source}\nversion={version}\nbuild_run_id={run_id}\nmanifest_sha256={digest}\n")
            if repro_run_id:
                output.write(f"repro_run_id={repro_run_id}\n")
    repro_note = f", repro {repro_run_id}" if repro_run_id else ""
    print(f"Verified {version}, code {manifest['versionCode']}, source {source}, build {run_id}/{attempt}{repro_note}")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as output:
            output.write(f"Reviewed candidate: `{version}` / code `{manifest['versionCode']}`\n\n"
                         f"Source: `{source}`; build: `{run_id}/{attempt}`\n\n"
                         f"Manifest SHA-256: `{digest}`\n")
            if repro_run_id:
                output.write(f"\nReproducible Release Verify: `{repro_run_id}`\n")


def fetch(args):
    directory = args.directory.resolve()
    require(not directory.exists(), "Output directory already exists; use a fresh destination")
    directory.parent.mkdir(parents=True, exist_ok=True)
    result = _resolve_and_download(args, directory)
    _emit_candidate_outputs(*result)


def verify_candidate_bundle(run_id, manifest_sha256, version, *, expected_attempt=None):
    """Download and verify an explicit candidate in a temp dir without leaving files behind."""
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary) / "bundle"
        args = argparse.Namespace(run_id=run_id, manifest_sha256=manifest_sha256, version=version, tag="")
        return _resolve_and_download(args, directory, expected_attempt=expected_attempt)[:6]


def resolve(args):
    """Resolve and verify a candidate before an approval gate without leaving files on disk."""
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary) / "bundle"
        result = _resolve_and_download(args, directory)
    _emit_candidate_outputs(*result)


def _stage_public_release_files(directory, public, version):
    for name in (f"whitenoise-android-{version}-arm64-v8a.apk", "release-manifest.json"):
        shutil.copyfile(directory / name, public / name)
    (public / "checksums-sha256.txt").write_text("".join(
        f"{sha256(path)}  ./{path.name}\n" for path in sorted(public.iterdir())))
    return {path.name: path for path in public.iterdir()}


def _verify_release_assets_match(release, files, *, require_complete=False):
    seen = set()
    for asset in release["assets"]:
        require(asset["name"] in files, "Unexpected release asset")
        seen.add(asset["name"])
        with tempfile.TemporaryFile() as stream:
            subprocess.run(["gh", "api", "-H", "Accept: application/octet-stream",
                            f"repos/{REPOSITORY}/releases/assets/{asset['id']}"], stdout=stream, check=True)
            stream.seek(0)
            require(hashlib.file_digest(stream, "sha256").hexdigest() == sha256(files[asset["name"]]),
                    "Existing release contains another candidate's bytes")
    if require_complete:
        require(seen == set(files), "Existing published release has incomplete asset set")


def github_draft(args):
    # fetch has already verified this directory in the same job. Refuse edits of
    # another candidate's draft, including a previous build of the same source.
    manifest = json.loads((args.directory / "release-manifest.json").read_text())
    version, source = manifest["versionName"], manifest["sourceCommit"]
    tag = check_tag(source, version)
    releases = json.loads(command("gh", "api", "--paginate", "--slurp",
                                 f"repos/{REPOSITORY}/releases?per_page=100"))
    existing = [r for page in releases for r in page if r["tag_name"] == tag]
    require(len(existing) <= 1, "Ambiguous release")
    # The reviewed bundle is larger than the public download surface. Preserve
    # its manifest for provenance, but keep Play and store inputs in CI artifacts.
    with tempfile.TemporaryDirectory() as temporary:
        files = _stage_public_release_files(args.directory, Path(temporary), version)
        if existing:
            release = existing[0]
            require(release["draft"], "Refusing to modify a published GitHub release")
            require(release["target_commitish"] == source, "Draft target differs from source")
            _verify_release_assets_match(release, files)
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
    validate_version(version)
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source commit")
    tag = f"v{version}"
    require(resolve_remote_tag(tag) == source, f"Release tag {tag} must already exist on origin pointing to {source}")
    repro = verify_repro_passed(source)
    releases = json.loads(command("gh", "api", "--paginate", "--slurp",
                                 f"repos/{REPOSITORY}/releases?per_page=100"))
    existing = [r for page in releases for r in page if r["tag_name"] == tag]
    require(len(existing) <= 1, "Ambiguous release")
    with tempfile.TemporaryDirectory() as temporary:
        files = _stage_public_release_files(args.directory, Path(temporary), version)
        if existing:
            release = existing[0]
            if not release["draft"]:
                _verify_release_assets_match(release, files, require_complete=True)
                print(f"GitHub release already published with identical bytes: {tag}.")
                return
            require(release["target_commitish"] == source, "Draft target differs from source")
            _verify_release_assets_match(release, files)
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
    for name in ("fetch", "resolve"):
        cmd = sub.add_parser(name)
        cmd.add_argument("--run-id", default="")
        cmd.add_argument("--version", default="")
        cmd.add_argument("--manifest-sha256", default="")
        cmd.add_argument("--tag", default="")
        cmd.add_argument("--expected-source", default="")
        cmd.add_argument("--expected-repro-run-id", default=None)
        cmd.add_argument("--require-repro", action="store_true")
        if name == "fetch":
            cmd.add_argument("--directory", type=Path, default=ROOT / "build/production-release")
    for name in ("github-draft", "github-release"):
        cmd = sub.add_parser(name)
        cmd.add_argument("--directory", type=Path, default=ROOT / "build/production-release")
    args = parser.parse_args()
    if args.command == "property":
        policy = properties()
        require(args.name in policy, f"Unknown release property: {args.name}")
        print(policy[args.name])
    elif args.command == "check-tag":
        check_tag(args.source, args.version)
    elif args.command == "fetch":
        fetch(args)
    elif args.command == "resolve":
        resolve(args)
    elif args.command == "github-draft":
        github_draft(args)
    else:
        github_release(args)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        raise SystemExit(f"Release verification failed: {error}")
