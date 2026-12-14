#!/usr/bin/env python3
"""Report first-attempt stability and wall time for scheduled develop CI."""

import argparse
from datetime import datetime
from itertools import takewhile
from urllib.parse import urlencode

from scripts.require_green_android_ci import FULL_UNIT_SHARDS, REQUIRED_JOB, api, attempt_jobs, full_run_for_source


FULL_TEST_JOBS = FULL_UNIT_SHARDS | {REQUIRED_JOB, 'Compile test sources (Play)', 'Compile test sources (Zapstore)'}


def scheduled_attempt(run_id):
    """Read attempt one for a scheduled run of develop's full Android workflow."""
    run = api(f'actions/runs/{run_id}/attempts/1')
    if (run['event'] != 'schedule' or run['run_attempt'] != 1
            or not full_run_for_source(run, 'develop', run['head_sha'])):
        raise ValueError(f'Run {run_id} is not a scheduled develop Android CI first attempt')
    return run


def outcome(run):
    """Count a success only when every required full-matrix test job passed."""
    if run['status'] != 'completed':
        return run['status']
    if run['conclusion'] != 'success':
        return run['conclusion']
    passed = {job['name'] for job in attempt_jobs(run['id'], 1) if job['conclusion'] == 'success'}
    return 'success' if FULL_TEST_JOBS <= passed else 'incomplete matrix'


def wall_minutes(run):
    """Return the elapsed wall time of a completed attempt in minutes."""
    if run['status'] != 'completed':
        return None
    start = datetime.fromisoformat(run['run_started_at'].replace('Z', '+00:00'))
    end = datetime.fromisoformat(run['updated_at'].replace('Z', '+00:00'))
    return (end - start).total_seconds() / 60


def report(recent, baseline, out=print):
    """Print first-attempt outcomes, separate retry counts and comparable durations."""
    reference = wall_minutes(baseline)
    if reference is None:
        raise ValueError('The baseline must be a completed schedule attempt')
    baseline_result = outcome(baseline)
    out(f"Baseline attempt 1: {reference:.1f} min ({baseline_result}) {baseline['html_url']}/attempts/1")
    results = []
    out('| Scheduled attempt 1 | Outcome | Wall time | Delta | Later attempts |')
    out('| --- | --- | ---: | ---: | ---: |')
    for latest in recent:
        first = scheduled_attempt(latest['id'])
        result = outcome(first)
        results.append(result)
        minutes = wall_minutes(first)
        elapsed = f'{minutes:.1f} min' if minutes is not None else '—'
        delta = f'{minutes - reference:+.1f} min' if result == baseline_result == 'success' else '—'
        first_link = first['html_url'] + '/attempts/1'
        out(f"| [{first['head_sha'][:10]}]({first_link}) | {result} | {elapsed} | {delta} | {latest['run_attempt'] - 1} |")
    streak = len(list(takewhile(lambda result: result == 'success', results)))
    out(f'\nConsecutive first-attempt full passes: {streak}.')


def main():
    """Report recent scheduled runs against the requested historical attempt."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--baseline-run', type=int, required=True)
    parser.add_argument('--since', help='Only include schedule runs created on or after this UTC date or time')
    args = parser.parse_args()
    filters = {'branch': 'develop', 'event': 'schedule', 'per_page': 10}
    if args.since:
        filters['created'] = f'>={args.since}'
    recent = api('actions/workflows/android-ci.yml/runs?' + urlencode(filters))['workflow_runs']
    report(sorted(recent, key=lambda run: run['created_at'], reverse=True), scheduled_attempt(args.baseline_run))


if __name__ == '__main__':
    main()
