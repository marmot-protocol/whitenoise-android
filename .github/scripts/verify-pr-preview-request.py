#!/usr/bin/env python3
"""Bind PR preview candidates to the builder's trusted request record.

The builder's "Resolve preview request" job runs no PR code. It publishes the
requested PR, head and channels as a notice annotation on its own check run.
Candidate jobs cannot write to that check run, so the publisher reads the record
from there and requires every downloaded candidate to match it.

Commands (JSONL inputs hold one GitHub API object per line):
  select-job JOBS_JSONL RUN_ATTEMPT
      Print the request job's check run path and attempt.
  verify ANNOTATIONS_JSONL RUN_ID REQUEST_ATTEMPT RUN_NUMBER CANDIDATES_DIR
      Validate the record and the candidates against it.
  candidates RUN_NUMBER CANDIDATES_DIR
      Describe the candidates from their own provenance. The publisher uses it
      to check that a fresh download still matches the verified request.
verify and candidates print pr_number=, head_sha= and channels= lines.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REQUEST_JOB = "Resolve preview request"
RECORD_TITLE = "pr-preview-request"
RECORD_KEYS = {"version", "run_id", "run_attempt", "pr_number", "head_sha", "channels"}
CHANNEL_SETS = (["stable"], ["stable", "isolated"])
PROVENANCE_KEYS = {"pr_number", "channel", "head_sha", "run_number"}
CHECK_RUN_URL = re.compile(r"https://api\.github\.com/(repos/[^/]+/[^/]+/check-runs/[1-9][0-9]*)")
HEX40 = re.compile(r"[0-9a-f]{40}")
NUMBER = re.compile(r"[1-9][0-9]*")


class RequestError(ValueError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise RequestError(message)


def is_positive_int(value: object) -> bool:
    return type(value) is int and value > 0


def read_jsonl(path: str) -> list[dict]:
    rows = []
    for line in Path(path).read_text().splitlines():
        if line.strip():
            row = json.loads(line)
            require(isinstance(row, dict), "API rows must be objects")
            rows.append(row)
    return rows


def select_request_job(jobs: list[dict], run_attempt: int) -> tuple[str, int]:
    """Return the check run and attempt that recorded the request for this attempt.

    A rerun of only some jobs lists each reused job again under the new attempt,
    with a new check run that has no annotations and the original start and
    completion times. Such a copy points back to the attempt that ran the job.
    """
    eligible = [
        job for job in jobs
        if job.get("name") == REQUEST_JOB
        and job.get("conclusion") == "success"
        and is_positive_int(job.get("run_attempt"))
        and job["run_attempt"] <= run_attempt
    ]
    require(bool(eligible), "the builder run has no successful request job for this attempt")
    by_attempt: dict[int, dict] = {}
    for job in eligible:
        require(job["run_attempt"] not in by_attempt, "the builder run has more than one request job for one attempt")
        by_attempt[job["run_attempt"]] = job
    selected = by_attempt[max(by_attempt)]
    timing = (selected.get("started_at"), selected.get("completed_at"))
    require(all(isinstance(value, str) and value for value in timing), "the request job has no timing")
    for attempt in sorted(by_attempt):
        earlier = by_attempt[attempt]
        if (earlier.get("started_at"), earlier.get("completed_at")) == timing:
            selected = earlier
            break
    match = CHECK_RUN_URL.fullmatch(str(selected.get("check_run_url", "")))
    require(match is not None, "the request job has no usable check run")
    return match.group(1), selected["run_attempt"]


def parse_record(annotations: list[dict], run_id: int, request_attempt: int) -> dict:
    records = [row for row in annotations if row.get("title") == RECORD_TITLE]
    require(len(records) == 1, "the request job must publish exactly one request record")
    require(records[0].get("annotation_level") == "notice", "the request record must be a notice")
    try:
        record = json.loads(records[0].get("message", ""))
    except json.JSONDecodeError as error:
        raise RequestError("the request record is not JSON") from error
    require(isinstance(record, dict) and set(record) == RECORD_KEYS, "the request record has unexpected fields")
    require(record["version"] == 1, "unsupported request record version")
    require(record["run_id"] == run_id, "the request record names another run")
    require(record["run_attempt"] == request_attempt, "the request record names another attempt")
    require(is_positive_int(record["pr_number"]), "the request record has an invalid PR number")
    require(isinstance(record["head_sha"], str) and HEX40.fullmatch(record["head_sha"]) is not None,
            "the request record has an invalid head")
    require(record["channels"] in CHANNEL_SETS, "the request record has invalid channels")
    return record


def read_provenance(path: Path) -> dict[str, str]:
    require(path.is_file(), f"{path} is missing")
    values: dict[str, str] = {}
    for line in path.read_text().splitlines():
        key, separator, value = line.partition("=")
        require(bool(separator) and key in PROVENANCE_KEYS and key not in values,
                f"{path} has an unexpected or repeated line")
        values[key] = value
    require(set(values) == PROVENANCE_KEYS, f"{path} is incomplete")
    return values


def read_candidates(candidates: Path, run_number: int) -> tuple[list[str], dict[str, str]]:
    """Return the candidate channels and their shared provenance."""
    require(candidates.is_dir(), "candidate directory is missing")
    present = sorted(entry.name for entry in candidates.iterdir())
    channels = next((option for option in CHANNEL_SETS if sorted(option) == present), None)
    require(channels is not None, "candidate channels are not a published channel set")
    shared: dict[str, str] | None = None
    for channel in channels:
        values = read_provenance(candidates / channel / "provenance.env")
        require(values.pop("channel") == channel, f"{channel} candidate names another channel")
        require(shared is None or values == shared, "candidates disagree on their source")
        shared = values
    assert shared is not None
    require(NUMBER.fullmatch(shared["pr_number"]) is not None, "candidate PR number is invalid")
    require(HEX40.fullmatch(shared["head_sha"]) is not None, "candidate head is invalid")
    require(shared["run_number"] == str(run_number), "candidates come from another run")
    return list(channels), shared


def verify(record: dict, candidates: Path, run_number: int) -> dict:
    channels, source = read_candidates(candidates, run_number)
    require(channels == record["channels"], "candidate channels differ from the request")
    require(source["pr_number"] == str(record["pr_number"]), "candidates name another PR")
    require(source["head_sha"] == record["head_sha"], "candidates name another head")
    return {"pr_number": record["pr_number"], "head_sha": record["head_sha"], "channels": channels}


def describe(candidates: Path, run_number: int) -> dict:
    channels, source = read_candidates(candidates, run_number)
    return {"pr_number": int(source["pr_number"]), "head_sha": source["head_sha"], "channels": channels}


def emit(result: dict) -> None:
    print(f"pr_number={result['pr_number']}")
    print(f"head_sha={result['head_sha']}")
    print(f"channels={','.join(result['channels'])}")


def positive(value: str) -> int:
    require(NUMBER.fullmatch(value) is not None, f"{value!r} is not a positive number")
    return int(value)


def main(argv: list[str]) -> int:
    try:
        command, *args = argv
        if command == "select-job" and len(args) == 2:
            selected = select_request_job(read_jsonl(args[0]), positive(args[1]))
            print(f"check_run={selected[0]}")
            print(f"request_attempt={selected[1]}")
        elif command == "verify" and len(args) == 5:
            record = parse_record(read_jsonl(args[0]), positive(args[1]), positive(args[2]))
            emit(verify(record, Path(args[4]), positive(args[3])))
        elif command == "candidates" and len(args) == 2:
            emit(describe(Path(args[1]), positive(args[0])))
        else:
            raise RequestError("usage: see module docstring")
    except (RequestError, ValueError, OSError) as error:
        print(f"::error::Preview request check failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
