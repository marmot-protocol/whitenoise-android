"""Require passing full Android CI on an exact staging or release commit.

Scheduled staging builds may instead select the newest first-parent ancestor
of the develop head whose full Android CI passed (see --fallback-ancestors).
"""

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
UNIT_SHARD_COUNT = 6
HISTORICAL_UNIT_SHARD_COUNTS = (4,)
UNIT_SHARD_NAME_RE = re.compile(r'^Unit tests and screenshots \((Play|Zapstore), shard (\d+)\)$')
SHARD_COUNT_LINE_RE = re.compile(
    r"^\s*ORG_GRADLE_PROJECT_ciTestShardCount:\s*['\"]?(\d+)['\"]?\s*$",
    re.MULTILINE,
)
SHARD_MATRIX_LINE_RE = re.compile(r'^\s*shard:\s*\[([0-9,\s]+)\]\s*$', re.MULTILINE)


def unit_shards_for_count(shard_count):
    """Return the complete two-flavor unit-test shard job names for one shard count."""
    if shard_count not in {UNIT_SHARD_COUNT, *HISTORICAL_UNIT_SHARD_COUNTS}:
        raise ValueError(f'Unsupported unit shard count: {shard_count}')
    return {
        f'Unit tests and screenshots ({flavor}, shard {shard})'
        for flavor in ('Play', 'Zapstore') for shard in range(shard_count)
    }


def workflow_unit_shard_count(source):
    """Read and validate the expected unit shard count from source's android-ci.yml."""
    try:
        text = subprocess.check_output(
            ['git', 'show', f'{source}:{WORKFLOW}'],
            stderr=subprocess.PIPE,
            text=True,
            timeout=30,
        )
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or '').strip()
        raise ValueError(f'Could not read {WORKFLOW} at {source}: {detail}') from error
    count_matches = SHARD_COUNT_LINE_RE.findall(text)
    if len(count_matches) != 1:
        raise ValueError(
            f'Expected one ORG_GRADLE_PROJECT_ciTestShardCount in {source}:{WORKFLOW}, found {len(count_matches)}'
        )
    shard_count = int(count_matches[0])
    unit_shards_for_count(shard_count)
    matrix_matches = SHARD_MATRIX_LINE_RE.findall(text)
    if len(matrix_matches) != 1:
        raise ValueError(
            f'Expected one unit-test shard matrix in {source}:{WORKFLOW}, found {len(matrix_matches)}'
        )
    matrix_shards = [int(value.strip()) for value in matrix_matches[0].split(',') if value.strip()]
    if matrix_shards != list(range(shard_count)):
        raise ValueError(
            f'Mismatched unit-test shard matrix {matrix_shards} for count {shard_count} in {source}:{WORKFLOW}'
        )
    return shard_count


FULL_UNIT_SHARDS = unit_shards_for_count(UNIT_SHARD_COUNT)


class PendingAndroidCi(ValueError):
    """Exact-commit CI evidence is temporarily unavailable."""


class ActiveAndroidCi(PendingAndroidCi):
    """Full CI for a scheduled staging candidate is queued or running."""


class TransientApiError(PendingAndroidCi):
    """A GitHub read failed temporarily, so the CI result itself is unknown."""


class RedAndroidCi(ValueError):
    """The latest decisive full CI result for the exact commit is not green."""


def api(path, *, paginate=False):
    """Read GitHub evidence using the workflow token or the local gh session."""
    flags = ['--paginate', '--slurp'] if paginate else []
    try:
        output = subprocess.check_output(
            ['gh', 'api', *flags, f'repos/{REPOSITORY}/{path}'], stderr=subprocess.PIPE, timeout=30,
        )
    except subprocess.TimeoutExpired as error:
        raise TransientApiError('GitHub CI evidence request timed out') from error
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or b'').decode(errors='replace').strip()
        if re.search(r'HTTP (429|5[0-9]{2})\b|i/o timeout|TLS handshake timeout|connection reset', detail, re.I):
            raise TransientApiError(f'GitHub CI evidence temporarily unavailable: {detail}') from error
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


def effective_run_jobs(run, *, required_shards=FULL_UNIT_SHARDS):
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
                for shard_name in required_shards:
                    by_name.setdefault(shard_name, []).append(job)
            else:
                by_name.setdefault(job['name'], []).append(job)
        for name, matching in by_name.items():
            if name not in resolved:
                resolved[name] = matching
        if required_shards <= resolved.keys() and required_shards == FULL_UNIT_SHARDS:
            break
    return latest_jobs, resolved


def has_complete_unit_shards(effective, *, unit_shard_count=UNIT_SHARD_COUNT):
    """True when the effective jobs match every required shard for unit_shard_count without higher shards."""
    expected = unit_shards_for_count(unit_shard_count)
    observed_shards = {name for name in effective if UNIT_SHARD_NAME_RE.match(name)}
    if observed_shards - expected:
        return False
    passed = {
        name for name, matching in effective.items()
        if len(matching) == 1
        and matching[0].get('status') == 'completed'
        and matching[0].get('conclusion') == 'success'
    }
    return expected <= passed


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


def decisive_attempt(run, branch, source, *, unit_shard_count=None):
    """Recover the newest substantive attempt, including a failure before an unfinished rerun."""
    resolved_shard_count = None
    if unit_shard_count is not None:
        unit_shards_for_count(unit_shard_count)
        resolved_shard_count = unit_shard_count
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
            if resolved_shard_count is None:
                resolved_shard_count = workflow_unit_shard_count(source)
            required_shards = unit_shards_for_count(resolved_shard_count)
            jobs, effective = effective_run_jobs(candidate, required_shards=required_shards)
            if not has_complete_unit_shards(effective, unit_shard_count=resolved_shard_count):
                continue
        if conclusion != 'cancelled':
            return candidate, conclusion, jobs
        if failed_before_cancellation(run_jobs(candidate)):
            return candidate, 'failed before cancellation', None
    return None


def require_green(branch, source, *, require_idle=False, unit_shard_count=None):
    """Require the latest decisive full run for the source and its successful aggregate."""
    if branch not in {'develop', 'master'} or not re.fullmatch(r'[0-9a-f]{40}', source or ''):
        raise ValueError('Require develop or master and a full source commit SHA')
    if unit_shard_count is not None:
        unit_shards_for_count(unit_shard_count)
    runs = collection(f'actions/workflows/android-ci.yml/runs?head_sha={source}&per_page=100', 'workflow_runs')
    full_runs = [run for run in runs if full_run_for_source(run, branch, source)]
    if require_idle and any(run.get('status') != 'completed' for run in full_runs):
        raise ActiveAndroidCi(f'Full Android CI is still active for {branch} at {source}')
    evidence = [
        attempt for run in full_runs
        if (attempt := decisive_attempt(run, branch, source, unit_shard_count=unit_shard_count)) is not None
    ]
    if not evidence:
        raise PendingAndroidCi(f'No completed full Android CI result for {branch} at {source}')
    run, conclusion, jobs = max(evidence, key=lambda result: (result[0]['updated_at'], result[0]['id']))
    if conclusion == 'failed before cancellation':
        raise RedAndroidCi(f'Full Android CI run {run["id"]} attempt {run["run_attempt"]} {conclusion} for {source}')
    if conclusion != 'success':
        raise RedAndroidCi(f'Full Android CI run {run["id"]} is {conclusion} for {source} (attempt {run["run_attempt"]})')
    required = [job for job in (run_jobs(run) if jobs is None else jobs) if job.get('name') == REQUIRED_JOB]
    if (len(required) != 1 or required[0].get('status') != 'completed'
            or required[0].get('conclusion') != 'success'):
        raise RedAndroidCi(f'Android CI run {run["id"]} has no passing required aggregate for {source}')
    return run['id']


def wait_for_green(branch, source, wait_seconds, *, while_active=False, unit_shard_count=None):
    """Poll for evidence until the deadline.

    Scheduled staging waits only for active full CI, even with prior green
    evidence. The activity and decisive evidence come from the same run list.
    Exact qualification can wait for any pending evidence. Both retry a
    temporary GitHub API error until the deadline.
    """
    shard_arg = {'unit_shard_count': unit_shard_count} if unit_shard_count is not None else {}
    deadline = time.monotonic() + wait_seconds
    while True:
        try:
            return require_green(branch, source, require_idle=while_active, **shard_arg)
        except (RedAndroidCi, PendingAndroidCi) as error:
            remaining = deadline - time.monotonic()
            retryable = isinstance(error, (ActiveAndroidCi, TransientApiError)) or (
                not while_active and isinstance(error, PendingAndroidCi)
            )
            if remaining <= 0 or not retryable:
                raise
            time.sleep(min(30, remaining))


def require_green_retrying(branch, source, attempts=3, delay=30, *, unit_shard_count=None):
    """Check one commit, retrying temporary API errors a bounded number of times."""
    shard_arg = {'unit_shard_count': unit_shard_count} if unit_shard_count is not None else {}
    for attempt in range(1, attempts + 1):
        try:
            return require_green(branch, source, **shard_arg)
        except TransientApiError:
            if attempt == attempts:
                raise
            time.sleep(delay)


def first_parent_history(head, limit):
    """List head and up to limit first-parent ancestors from the local checkout, newest first."""
    output = subprocess.check_output(
        ['git', 'rev-list', '--first-parent', f'--max-count={limit + 1}', head], text=True, timeout=30,
    )
    history = output.split()
    if not history or history[0] != head or not all(re.fullmatch(r'[0-9a-f]{40}', sha) for sha in history):
        raise ValueError(f'Local first-parent history does not start at {head}')
    return history


def select_green(branch, head, wait_seconds, fallback_ancestors, *, unit_shard_count=None):
    """Return the head if its full CI is green, else its newest green first-parent ancestor.

    The head's CI is awaited only while a run is still active. A red, cancelled
    or absent result moves on to the ancestors, newest first, each checked
    by the exact-commit rules without waiting for active runs. Errors other
    than red or pending evidence stop the selection, and so does a temporary
    API error that outlasts its retries: an unknown result must never make an
    older commit win.
    """
    shard_arg = {'unit_shard_count': unit_shard_count} if unit_shard_count is not None else {}
    try:
        return head, wait_for_green(branch, head, wait_seconds, while_active=True, **shard_arg)
    except TransientApiError:
        raise
    except (RedAndroidCi, PendingAndroidCi) as error:
        print(f'::warning title=Develop head is not green::{error}; checking earlier {branch} commits')
    history = first_parent_history(head, fallback_ancestors)
    for source in history[1:]:
        try:
            return source, require_green_retrying(branch, source, **shard_arg)
        except TransientApiError:
            raise
        except (RedAndroidCi, PendingAndroidCi) as error:
            print(f'Skipping {source}: {error}')
    raise ValueError(
        f'No full Android CI success for {head} or its {len(history) - 1} first-parent ancestors'
        f' checked back to {history[-1]}'
    )


def main():
    """Report the exact successful run or fail the release qualification step."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('branch', choices=('develop', 'master'))
    parser.add_argument('source')
    parser.add_argument('--wait-seconds', type=int, default=0, help='Maximum time to wait for a CI result')
    parser.add_argument('--fallback-ancestors', type=int, default=0,
                        help='Accept the newest green of this many first-parent ancestors when the source is not green')
    parser.add_argument('--unit-shards', type=int, choices=(4, 6), default=None,
                        help='Override unit-test shard count per flavor (defaults to the source commit android-ci.yml)')
    parser.add_argument('--output', help='Append sha=<qualified commit> to this file, such as $GITHUB_OUTPUT')
    args = parser.parse_args()
    if args.wait_seconds < 0:
        parser.error('--wait-seconds must be nonnegative')
    if not 0 <= args.fallback_ancestors <= 100:
        parser.error('--fallback-ancestors must be between 0 and 100')
    shard_arg = {'unit_shard_count': args.unit_shards} if args.unit_shards is not None else {}
    try:
        if args.fallback_ancestors:
            source, run_id = select_green(
                args.branch, args.source, args.wait_seconds, args.fallback_ancestors, **shard_arg,
            )
        else:
            source, run_id = args.source, wait_for_green(
                args.branch, args.source, args.wait_seconds, **shard_arg,
            )
        if args.output:
            with open(args.output, 'a', encoding='utf-8') as output:
                output.write(f'sha={source}\n')
    except (ValueError, OSError, KeyError, TypeError, AttributeError, subprocess.SubprocessError) as error:
        print(f'Android CI qualification failed: {error}', file=sys.stderr)
        return 1
    if source != args.source:
        print(f'::notice title=Staging source fell back::Building {source} instead of develop head {args.source}')
    print(f'Full Android CI passed for {source} in run {run_id}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
