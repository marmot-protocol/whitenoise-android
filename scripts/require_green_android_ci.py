"""Require passing full Android CI on an exact staging or release commit."""

import argparse
import json
import re
import subprocess
import sys


REPOSITORY = 'marmot-protocol/whitenoise-android'
WORKFLOW = '.github/workflows/android-ci.yml'
REQUIRED_JOB = 'Compile, test, ktlint, detekt, Android lint'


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


def require_green(branch, source):
    """Return the latest completed full run for the source only if its aggregate passed."""
    if branch not in {'develop', 'master'} or not re.fullmatch(r'[0-9a-f]{40}', source or ''):
        raise ValueError('Require develop or master and a full source commit SHA')
    runs = api(f'actions/workflows/android-ci.yml/runs?head_sha={source}&status=completed&per_page=100')
    eligible = [run for run in runs['workflow_runs']
                if run.get('status') == 'completed' and full_run_for_source(run, branch, source)]
    if not eligible:
        raise ValueError(f'No completed full Android CI run for {branch} at {source}')
    latest = max(eligible, key=lambda run: (run['updated_at'], run['id']))
    if latest.get('conclusion') != 'success':
        raise ValueError(f'Full Android CI run {latest["id"]} is {latest.get("conclusion")} for {source}')
    run_id, attempt = latest['id'], latest['run_attempt']
    if any(type(number) is not int or number < 1 for number in (run_id, attempt)):
        raise ValueError('Invalid CI run or attempt identifier')
    jobs = api(f'actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100')['jobs']
    required = [job for job in jobs if job.get('name') == REQUIRED_JOB]
    if (len(required) != 1 or required[0].get('status') != 'completed'
            or required[0].get('conclusion') != 'success'):
        raise ValueError(f'Android CI run {run_id} has no passing required aggregate for {source}')
    return run_id


def main():
    """Report the exact successful run or fail the release qualification step."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('branch', choices=('develop', 'master'))
    parser.add_argument('source')
    args = parser.parse_args()
    try:
        run_id = require_green(args.branch, args.source)
    except (ValueError, OSError, KeyError, TypeError, AttributeError, subprocess.SubprocessError) as error:
        print(f'Android CI qualification failed: {error}', file=sys.stderr)
        return 1
    print(f'Full Android CI passed for {args.source} in run {run_id}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
