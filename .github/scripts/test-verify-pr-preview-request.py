#!/usr/bin/env python3
"""Tests for binding PR preview candidates to the builder's request record."""

from __future__ import annotations

import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
import hashlib
from pathlib import Path

SCRIPT = Path(__file__).with_name("verify-pr-preview-request.py")
SPEC = importlib.util.spec_from_file_location("verify_pr_preview_request", SCRIPT)
verifier = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(verifier)

REPO = "marmot-protocol/whitenoise-android"
RUN_ID = 47423178542
RUN_NUMBER = 812
HEAD = "a" * 40
OTHER_HEAD = "b" * 40


def job(name="Resolve preview request", attempt=1, conclusion="success", check_run=900, started=None):
    started = started or f"2026-12-04T22:2{attempt}:48Z"
    return {
        "name": name,
        "run_attempt": attempt,
        "conclusion": conclusion,
        "started_at": started,
        "completed_at": started.replace(":48Z", ":52Z"),
        "check_run_url": f"https://api.github.com/repos/{REPO}/check-runs/{check_run}",
    }


def record(**overrides):
    value = {
        "version": 1,
        "run_id": RUN_ID,
        "run_attempt": 1,
        "pr_number": 42,
        "head_sha": HEAD,
        "channels": ["stable"],
    }
    value.update(overrides)
    return value


def annotation(message, title="pr-preview-request", level="notice"):
    if not isinstance(message, str):
        message = json.dumps(message, separators=(",", ":"))
    return {"title": title, "annotation_level": level, "message": message, "path": ".github"}


STABLE_JOB = "Build untrusted preview candidates (stable)"
ISOLATED_JOB = "Build untrusted preview candidates (isolated)"


def upload(channel, artifact_id, created, run_id=RUN_ID, expired=False, digest=None):
    return {
        "id": artifact_id,
        "name": f"pr-preview-{channel}",
        "digest": digest or "sha256:" + f"{artifact_id:064x}",
        "created_at": created,
        "expired": expired,
        "workflow_run": {"id": run_id},
    }


def bundle(path, entries):
    with zipfile.ZipFile(path, "w") as archive:
        for name, data, mode in entries:
            info = zipfile.ZipInfo(name)
            info.external_attr = mode << 16
            archive.writestr(info, data)
    return "sha256:" + hashlib.sha256(Path(path).read_bytes()).hexdigest()


class CandidateTree:
    def __init__(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name) / "candidates"

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.directory.cleanup()

    def add(self, channel, pr_number="42", head_sha=HEAD, run_number=RUN_NUMBER, extra="", label=None):
        folder = self.root / channel
        folder.mkdir(parents=True)
        (folder / "provenance.env").write_text(
            f"pr_number={pr_number}\nchannel={label or channel}\nhead_sha={head_sha}\n"
            f"run_number={run_number}\n{extra}"
        )
        return self


class SelectJobTests(unittest.TestCase):
    def test_selects_the_request_job_check_run(self):
        jobs = [job("Build untrusted preview candidates (stable)", check_run=1), job(check_run=900)]
        self.assertEqual((f"repos/{REPO}/check-runs/900", 1), verifier.select_request_job(jobs, 1))

    def test_refuses_a_run_without_request_job(self):
        jobs = [job("Build untrusted preview candidates (stable)")]
        with self.assertRaises(verifier.RequestError):
            verifier.select_request_job(jobs, 1)

    def test_partial_rerun_follows_the_reused_request_to_its_original_run(self):
        # Shape observed from GitHub after rerunning one build job: the request
        # job is listed again under attempt 2 with a new, unannotated check run.
        original = job(attempt=1, check_run=900)
        reused = {**job(attempt=2, check_run=905), "started_at": original["started_at"],
                  "completed_at": original["completed_at"]}
        jobs = [original, job("Build untrusted preview candidates (stable)", attempt=2), reused]
        self.assertEqual((f"repos/{REPO}/check-runs/900", 1), verifier.select_request_job(jobs, 2))
        self.assertEqual((f"repos/{REPO}/check-runs/900", 1), verifier.select_request_job(jobs[:2], 2))

    def test_full_rerun_uses_the_newest_request_up_to_the_attempt(self):
        jobs = [job(attempt=1, check_run=900), job(attempt=2, check_run=901), job(attempt=3, check_run=902)]
        self.assertEqual((f"repos/{REPO}/check-runs/901", 2), verifier.select_request_job(jobs, 2))

    def test_rejects_unsuccessful_ambiguous_or_foreign_request_jobs(self):
        for jobs in (
            [job(conclusion="failure")],
            [job(conclusion="skipped")],
            [job(attempt=2)],
            [job(check_run=900), job(check_run=901)],
            [{**job(), "check_run_url": "https://example.com/repos/a/b/check-runs/1"}],
            [{**job(), "run_attempt": True}],
            [{**job(), "started_at": None}],
        ):
            with self.subTest(jobs=jobs), self.assertRaises(verifier.RequestError):
                verifier.select_request_job(jobs, 1)


class RecordTests(unittest.TestCase):
    def test_accepts_one_matching_notice(self):
        notes = [annotation("ordinary note", title=""), annotation(record())]
        self.assertEqual(record(), verifier.parse_record(notes, RUN_ID, 1))

    def test_rejects_missing_duplicate_or_malformed_records(self):
        for notes in (
            [],
            [annotation(record()), annotation(record(pr_number=43))],
            [annotation(record(), level="warning")],
            [annotation("not json")],
            [annotation([record()])],
            [annotation({**record(), "extra": True})],
            [annotation(record(version=2))],
            [annotation(record(run_id=RUN_ID + 1))],
            [annotation(record(run_attempt=2))],
            [annotation(record(pr_number="42"))],
            [annotation(record(pr_number=0))],
            [annotation(record(pr_number=True))],
            [annotation(record(head_sha=HEAD.upper()))],
            [annotation(record(head_sha=HEAD[:12]))],
            [annotation(record(channels=["isolated"]))],
            [annotation(record(channels=["isolated", "stable"]))],
            [annotation(record(channels=["stable", "stable"]))],
        ):
            with self.subTest(notes=notes), self.assertRaises(verifier.RequestError):
                verifier.parse_record(notes, RUN_ID, 1)


class CandidateBindingTests(unittest.TestCase):
    def test_publishes_the_requested_current_head_preview(self):
        with CandidateTree() as tree:
            tree.add("stable")
            self.assertEqual(
                {"pr_number": 42, "head_sha": HEAD, "channels": ["stable"]},
                verifier.verify(record(), tree.root, RUN_NUMBER),
            )

    def test_publishes_a_requested_isolated_preview(self):
        with CandidateTree() as tree:
            tree.add("stable").add("isolated")
            result = verifier.verify(record(channels=["stable", "isolated"]), tree.root, RUN_NUMBER)
            self.assertEqual(["stable", "isolated"], result["channels"])

    def test_rejects_candidates_attributed_to_another_request(self):
        cases = (
            ("another PR", record(), {"pr_number": "43"}),
            ("another head", record(), {"head_sha": OTHER_HEAD}),
            ("another run", record(), {"run_number": RUN_NUMBER + 1}),
            ("unrequested isolated", record(), "isolated"),
            ("missing isolated", record(channels=["stable", "isolated"]), None),
        )
        for label, request, change in cases:
            with self.subTest(label), CandidateTree() as tree:
                tree.add("stable", **(change if isinstance(change, dict) else {}))
                if change == "isolated":
                    tree.add("isolated")
                with self.assertRaises(verifier.RequestError):
                    verifier.verify(request, tree.root, RUN_NUMBER)

    def test_rejects_malformed_candidate_provenance(self):
        cases = (
            {"extra": "pr_number=43\n"},
            {"extra": "signer=other\n"},
            {"label": "isolated"},
            {"pr_number": "042"},
            {"head_sha": "short"},
        )
        for change in cases:
            with self.subTest(change), CandidateTree() as tree:
                tree.add("stable", **change)
                with self.assertRaises(verifier.RequestError):
                    verifier.describe(tree.root, RUN_NUMBER)
        with CandidateTree() as tree:
            tree.add("stable").add("isolated", head_sha=OTHER_HEAD)
            with self.assertRaises(verifier.RequestError):
                verifier.describe(tree.root, RUN_NUMBER)
        with CandidateTree() as tree:
            tree.add("stable").add("debug")
            with self.assertRaises(verifier.RequestError):
                verifier.describe(tree.root, RUN_NUMBER)


class SelectArtifactTests(unittest.TestCase):
    # Times follow the job() helper: attempt N runs 22:2N:48Z to 22:2N:52Z.
    def test_partial_rerun_takes_the_new_stable_and_the_reused_isolated_candidate(self):
        # Shape observed from GitHub after rerunning only the stable build job.
        isolated = job(ISOLATED_JOB, attempt=1)
        jobs = [
            job(attempt=1), job(STABLE_JOB, attempt=1), isolated,
            {**job(attempt=2), "started_at": "2026-12-04T22:21:48Z", "completed_at": "2026-12-04T22:21:52Z"},
            job(STABLE_JOB, attempt=2),
            {**job(ISOLATED_JOB, attempt=2), "started_at": isolated["started_at"],
             "completed_at": isolated["completed_at"]},
        ]
        artifacts = [
            upload("stable", 11, "2026-12-04T22:21:50Z"),
            upload("isolated", 12, "2026-12-04T22:21:51Z"),
            upload("stable", 21, "2026-12-04T22:22:50Z"),
        ]
        first = verifier.select_artifacts(jobs, artifacts, RUN_ID, 1)
        self.assertEqual({"stable": 11, "isolated": 12}, {k: v[0] for k, v in first.items()})
        second = verifier.select_artifacts(jobs, artifacts, RUN_ID, 2)
        self.assertEqual({"stable": 21, "isolated": 12}, {k: v[0] for k, v in second.items()})

    def test_earlier_attempt_ignores_a_failed_rerun_upload(self):
        jobs = [job(attempt=1), job(STABLE_JOB, attempt=1), job(attempt=2), job(STABLE_JOB, attempt=2, conclusion="failure")]
        artifacts = [upload("stable", 11, "2026-12-04T22:21:50Z"), upload("stable", 21, "2026-12-04T22:22:50Z")]
        self.assertEqual({"stable": (11, "sha256:" + f"{11:064x}")}, verifier.select_artifacts(jobs, artifacts, RUN_ID, 1))
        with self.assertRaises(verifier.RequestError):
            verifier.select_artifacts(jobs, artifacts, RUN_ID, 2)

    def test_rejects_missing_ambiguous_or_foreign_candidates(self):
        jobs = [job(attempt=1), job(STABLE_JOB, attempt=1)]
        inside = "2026-12-04T22:21:50Z"
        for artifacts in (
            [],
            [upload("stable", 11, inside), upload("stable", 12, inside)],
            [upload("stable", 11, "2026-12-04T22:21:53Z")],
            [upload("stable", 11, inside, run_id=RUN_ID + 1)],
            [upload("stable", 11, inside, expired=True)],
            [upload("stable", 11, inside, digest="sha256:short")],
            [{**upload("stable", 11, inside), "id": "11"}],
            [{**upload("stable", 11, inside), "name": "pr-preview-stable-diagnostics"}],
        ):
            with self.subTest(artifacts=artifacts), self.assertRaises(verifier.RequestError):
                verifier.select_artifacts(jobs, artifacts, RUN_ID, 1)
        with self.assertRaises(verifier.RequestError):
            verifier.select_artifacts([job(ISOLATED_JOB)], [upload("isolated", 12, inside)], RUN_ID, 1)


class ExtractTests(unittest.TestCase):
    def test_unpacks_a_flat_candidate_with_the_selected_digest(self):
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "stable.zip"
            digest = bundle(archive, [("provenance.env", b"x", 0o100644), ("app.apk", b"apk", 0o100644)])
            verifier.extract(archive, digest, Path(directory) / "out" / "stable")
            self.assertEqual(b"apk", (Path(directory) / "out" / "stable" / "app.apk").read_bytes())

    def test_rejects_substituted_or_unsafe_archives(self):
        regular = 0o100644
        cases = (
            ("digest", [("app.apk", b"apk", regular)]),
            ("traversal", [("../app.apk", b"apk", regular)]),
            ("subdirectory", [("nested/app.apk", b"apk", regular)]),
            ("symlink", [("app.apk", b"/etc/passwd", 0o120777)]),
            ("duplicate", [("app.apk", b"a", regular), ("app.apk", b"b", regular)]),
        )
        for label, entries in cases:
            with self.subTest(label), tempfile.TemporaryDirectory() as directory:
                archive = Path(directory) / "stable.zip"
                with __import__("warnings").catch_warnings():
                    __import__("warnings").simplefilter("ignore")
                    digest = bundle(archive, entries)
                if label == "digest":
                    digest = "sha256:" + "0" * 64
                with self.assertRaises(verifier.RequestError):
                    verifier.extract(archive, digest, Path(directory) / "out")
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "stable.zip"
            digest = bundle(archive, [("app.apk", b"apk", regular)])
            (Path(directory) / "out").mkdir()
            with self.assertRaises(FileExistsError):
                verifier.extract(archive, digest, Path(directory) / "out")


class CommandTests(unittest.TestCase):
    def run_script(self, *args):
        return subprocess.run(
            [sys.executable, "-I", str(SCRIPT), *map(str, args)],
            capture_output=True, text=True, check=False,
        )

    def test_command_line_binds_record_and_candidates(self):
        with tempfile.TemporaryDirectory() as directory, CandidateTree() as tree:
            tree.add("stable").add("isolated")
            jobs = Path(directory) / "jobs.jsonl"
            jobs.write_text("\n".join(json.dumps(row) for row in [job("Build"), job(check_run=900)]) + "\n")
            selected = self.run_script("select-job", jobs, 1)
            self.assertEqual(0, selected.returncode, selected.stderr)
            self.assertEqual(f"check_run=repos/{REPO}/check-runs/900\nrequest_attempt=1\n", selected.stdout)

            notes = Path(directory) / "annotations.jsonl"
            notes.write_text(json.dumps(annotation(record(channels=["stable", "isolated"]))) + "\n")
            verified = self.run_script("verify", notes, RUN_ID, 1, RUN_NUMBER, tree.root)
            self.assertEqual(0, verified.returncode, verified.stderr)
            expected = f"pr_number=42\nhead_sha={HEAD}\nchannels=stable,isolated\n"
            self.assertEqual(expected, verified.stdout)
            described = self.run_script("candidates", RUN_NUMBER, tree.root)
            self.assertEqual(expected, described.stdout)

            notes.write_text(json.dumps(annotation(record(pr_number=43, channels=["stable", "isolated"]))) + "\n")
            refused = self.run_script("verify", notes, RUN_ID, 1, RUN_NUMBER, tree.root)
            self.assertEqual(1, refused.returncode)
            self.assertEqual("", refused.stdout)

    def test_run_without_request_record_cannot_reach_signing(self):
        with tempfile.TemporaryDirectory() as directory:
            jobs = Path(directory) / "jobs.jsonl"
            jobs.write_text(json.dumps(job("Build untrusted preview candidates (stable)")) + "\n")
            refused = self.run_script("select-job", jobs, 1)
            self.assertEqual(1, refused.returncode)
            self.assertEqual("", refused.stdout)


if __name__ == "__main__":
    unittest.main()
