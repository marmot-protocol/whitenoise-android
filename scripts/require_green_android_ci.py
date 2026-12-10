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


class PendingAndroidCi(ValueError):
    """No completed, non-cancelled result is available for the exact commit."""


def api(path):
    """Read GitHub evidence using the workflow token or the local gh session."""
    return json.loads(subprocess.check_output(
        ['gh', 'api', f'repos/{REPOSITORY}/{path}'], timeout=30,
    ))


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


def run_jobs(run):
    """Read the jobs belonging to the observed attempt of the exact CI run."""
    run_id, attempt = run['id'], run['run_attempt']
    if any(type(number) is not int or number < 1 for number in (run_id, attempt)):
        raise ValueError('Invalid CI run or attempt identifier')
    return api(f'actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100')['jobs']


def failed_before_cancellation(jobs):
    """Separate a failed job from the aggregate's expected failure after cancellation."""
    cancelled_jobs = any(job.get('conclusion') == 'cancelled' for job in jobs)
    return any(job.get('conclusion') in {'failure', 'timed_out', 'startup_failure', 'action_required'}
               and (job.get('name') != REQUIRED_JOB or not cancelled_jobs) for job in jobs)


def require_green(branch, source):
    """Require the latest decisive full run for the source and its successful aggregate."""
    if branch not in {'develop', 'master'} or not re.fullmatch(r'[0-9a-f]{40}', source or ''):
        raise ValueError('Require develop or master and a full source commit SHA')
    runs = api(f'actions/workflows/android-ci.yml/runs?head_sha={source}&status=completed&per_page=100')
    eligible = [run for run in runs['workflow_runs']
                if run.get('status') == 'completed' and full_run_for_source(run, branch, source)]
    for run in sorted(eligible, key=lambda item: (item['updated_at'], item['id']), reverse=True):
        conclusion = run.get('conclusion')
        if conclusion == 'cancelled':
            if failed_before_cancellation(run_jobs(run)):
                raise ValueError(f'Full Android CI run {run["id"]} failed before cancellation for {source}')
            continue
        if conclusion != 'success':
            raise ValueError(f'Full Android CI run {run["id"]} is {conclusion} for {source}')
        required = [job for job in run_jobs(run) if job.get('name') == REQUIRED_JOB]
        if (len(required) != 1 or required[0].get('status') != 'completed'
                or required[0].get('conclusion') != 'success'):
            raise ValueError(f'Android CI run {run["id"]} has no passing required aggregate for {source}')
        return run['id']
    raise PendingAndroidCi(f'No completed full Android CI result for {branch} at {source}')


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
