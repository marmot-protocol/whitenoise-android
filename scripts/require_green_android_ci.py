"""Require passing full Android CI on an exact staging or release commit."""

import argparse
import json
import re
import subprocess
import sys
import time


REPOSITORY = 'marmot-protocol/whitenoise-android'
WORKFLOW = '.github/workflows/android-ci.yml'
REQUIRED_JOB = 'Compile, test, ktlint, detekt, Android lint'
AGGREGATE_DEPENDENCIES = {
    'Classify complete PR changes',
    'Validate tooling and documentation contracts',
    'Verify real ZSP v2 publishing contract',
    'Compose compiler metrics and stability reports',
    'Screenshot ownership and coverage',
    'Compile and flavor-check Play',
}
AGGREGATE_MATRIX_PREFIXES = (
    'Build contracts (', 'Compile test sources (', 'Android lint (', 'Unit tests and screenshots (',
)
FULL_UNIT_SHARDS = {
    f'Unit tests and screenshots ({flavor}, shard {shard})'
    for flavor in ('Play', 'Zapstore') for shard in range(4)
}


class PendingAndroidCi(ValueError):
    """Exact-commit CI evidence is temporarily unavailable."""


def api(path, *, paginate=False):
    """Read GitHub evidence using the workflow token or the local gh session."""
    flags = ['--paginate', '--slurp'] if paginate else []
    try:
        output = subprocess.check_output(
            ['gh', 'api', *flags, f'repos/{REPOSITORY}/{path}'], stderr=subprocess.PIPE, timeout=30,
        )
    except subprocess.TimeoutExpired as error:
        raise PendingAndroidCi('GitHub CI evidence request timed out') from error
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or b'').decode(errors='replace').strip()
        if re.search(r'HTTP (429|5[0-9]{2})\b|i/o timeout|TLS handshake timeout|connection reset', detail, re.I):
            raise PendingAndroidCi(f'GitHub CI evidence temporarily unavailable: {detail}') from error
        raise ValueError(f'GitHub rejected the CI evidence request: {detail}') from error
    return json.loads(output)


def collection(path, key):
    """Collect every page of runs or jobs without combining gh's slurp and jq flags."""
    return [item for page in api(path, paginate=True) for item in page[key]]


def full_run_for_source(run, branch, source):
    """Bind evidence to an event that selects full validation for the requested branch."""
    if (run.get('path') != WORKFLOW or run.get('head_sha') != source
            or run.get('repository', {}).get('full_name') != REPOSITORY
            or (run.get('head_repository') or {}).get('full_name') != REPOSITORY):
        return False
    event = run.get('event')
    head = run.get('head_branch') or ''
    if event == 'merge_group':
        return branch == 'master' and head.startswith('gh-readonly-queue/master/')
    return head == branch and event in {'push', 'schedule', 'workflow_dispatch'}


def attempt_jobs(run_id, attempt):
    """Read the jobs belonging to one numbered attempt of the exact CI run."""
    if any(type(number) is not int or number < 1 for number in (run_id, attempt)):
        raise ValueError('Invalid CI run or attempt identifier')
    return collection(f'actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100', 'jobs')


def run_jobs(run):
    """Read the jobs belonging to the observed attempt of the exact CI run."""
    return attempt_jobs(run['id'], run['run_attempt'])


def _is_skipped_unit_matrix(job):
    """True when GitHub skipped the unit-test matrix before expanding its shards."""
    name = job.get('name') or ''
    return (
        job.get('conclusion') == 'skipped'
        and name.startswith('Unit tests and screenshots (')
        and '${{' in name
    )


def effective_run_jobs(run):
    """Build the latest job result per name across attempts up to this attempt.

    GitHub's "Re-run failed jobs" leaves passing jobs in earlier attempts, so a
    partial retry's attempt endpoint only lists the re-run jobs. Walking from
    the observed attempt back to attempt 1 preserves carried-over passes while
    respecting newer explicit skips or failures. When a newer attempt skips the
    entire unit-test matrix before expansion, GitHub reports one unexpanded
    skipped job, which counts as a skip for every shard in that attempt.
    """
    run_id, number = run['id'], run['run_attempt']
    latest_jobs = attempt_jobs(run_id, number)
    resolved = {}
    for attempt in range(number, 0, -1):
        jobs = latest_jobs if attempt == number else attempt_jobs(run_id, attempt)
        by_name = {}
        for job in jobs:
            if _is_skipped_unit_matrix(job):
                for shard_name in FULL_UNIT_SHARDS:
                    by_name.setdefault(shard_name, []).append(job)
            else:
                by_name.setdefault(job['name'], []).append(job)
        for name, matching in by_name.items():
            if name not in resolved:
                resolved[name] = matching
        if FULL_UNIT_SHARDS <= resolved.keys():
            break
    return latest_jobs, resolved


def failed_before_cancellation(jobs):
    """Separate a failed job from the aggregate's expected failure after cancellation."""
    dependencies = [
        job for job in jobs
        if job['name'] in AGGREGATE_DEPENDENCIES or job['name'].startswith(AGGREGATE_MATRIX_PREFIXES)
    ]
    cancelled_dependency = any(job.get('conclusion') == 'cancelled' for job in dependencies)
    if any(job.get('conclusion') not in {'success', 'skipped', 'cancelled'} for job in dependencies):
        return True
    return any(job.get('conclusion') in {'failure', 'timed_out', 'startup_failure', 'action_required'}
               and (job.get('name') != REQUIRED_JOB or not cancelled_dependency) for job in jobs)


def decisive_attempt(run, branch, source):
    """Recover the newest substantive attempt, including a failure before an unfinished rerun."""
    run_id, number = run['id'], run['run_attempt']
    if any(type(value) is not int or value < 1 for value in (run_id, number)):
        raise ValueError('Invalid CI run or attempt identifier')
    for attempt in range(number, 0, -1):
        candidate = run if attempt == number else api(f'actions/runs/{run_id}/attempts/{attempt}')
        if (candidate.get('id') != run_id or candidate.get('run_attempt') != attempt
                or not full_run_for_source(candidate, branch, source)):
            raise ValueError(f'GitHub returned a mismatched CI attempt for run {run_id}')
        if candidate.get('status') != 'completed':
            if attempt != number:
                raise ValueError(f'Past CI attempt {attempt} is incomplete in run {run_id}')
            continue
        conclusion = candidate.get('conclusion')
        jobs = None
        if conclusion == 'success' and branch == 'master' and candidate.get('event') == 'push':
            # A push that reused merge-group validation cannot give that older
            # evidence a new timestamp. Its exact merge-group run stands on its own.
            # Across partial retries ("Re-run failed jobs"), passing shards stay
            # on earlier attempts while explicit skips in a newer attempt win.
            jobs, effective = effective_run_jobs(candidate)
            passed = {
                name for name, matching in effective.items()
                if len(matching) == 1
                and matching[0].get('status') == 'completed'
                and matching[0].get('conclusion') == 'success'
            }
            if not FULL_UNIT_SHARDS <= passed:
                continue
        if conclusion != 'cancelled':
            return candidate, conclusion, jobs
        if failed_before_cancellation(run_jobs(candidate)):
            return candidate, 'failed before cancellation', None
    return None


def require_green(branch, source):
    """Require the latest decisive full run for the source and its successful aggregate."""
    if branch not in {'develop', 'master'} or not re.fullmatch(r'[0-9a-f]{40}', source or ''):
        raise ValueError('Require develop or master and a full source commit SHA')
    runs = collection(f'actions/workflows/android-ci.yml/runs?head_sha={source}&per_page=100', 'workflow_runs')
    evidence = [
        attempt for run in runs if full_run_for_source(run, branch, source)
        if (attempt := decisive_attempt(run, branch, source)) is not None
    ]
    if not evidence:
        raise PendingAndroidCi(f'No completed full Android CI result for {branch} at {source}')
    run, conclusion, jobs = max(evidence, key=lambda result: (result[0]['updated_at'], result[0]['id']))
    if conclusion == 'failed before cancellation':
        raise ValueError(f'Full Android CI run {run["id"]} attempt {run["run_attempt"]} {conclusion} for {source}')
    if conclusion != 'success':
        raise ValueError(f'Full Android CI run {run["id"]} is {conclusion} for {source} (attempt {run["run_attempt"]})')
    required = [job for job in (run_jobs(run) if jobs is None else jobs) if job.get('name') == REQUIRED_JOB]
    if (len(required) != 1 or required[0].get('status') != 'completed'
            or required[0].get('conclusion') != 'success'):
        raise ValueError(f'Android CI run {run["id"]} has no passing required aggregate for {source}')
    return run['id']


def wait_for_green(branch, source, wait_seconds):
    """Poll only while evidence is pending and fail immediately on a decisive red result."""
    deadline = time.monotonic() + wait_seconds
    while True:
        try:
            return require_green(branch, source)
        except PendingAndroidCi:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise
            time.sleep(min(30, remaining))


def main():
    """Report the exact successful run or fail the release qualification step."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('branch', choices=('develop', 'master'))
    parser.add_argument('source')
    parser.add_argument('--wait-seconds', type=int, default=0, help='Maximum time to wait for a CI result')
    args = parser.parse_args()
    if args.wait_seconds < 0:
        parser.error('--wait-seconds must be nonnegative')
    try:
        run_id = wait_for_green(args.branch, args.source, args.wait_seconds)
    except (ValueError, OSError, KeyError, TypeError, AttributeError, subprocess.SubprocessError) as error:
        print(f'Android CI qualification failed: {error}', file=sys.stderr)
        return 1
    print(f'Full Android CI passed for {args.source} in run {run_id}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
