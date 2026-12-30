#!/usr/bin/env python3
"""Verify the changed JVM test classes, and those that the change is most likely to break, for one distribution."""

import argparse
import os
from pathlib import Path
import re
import subprocess
import time

from scripts.affected_jvm_tests import rank_tests, touched_lines
from scripts.check_ci_changes import changed_jvm_tests, complete_diff, supplemental_campaigns_diff
from scripts.check_instrumented_required_cases import case_outcomes


AFFECTED_FLAVOR = 'Zapstore'
AFFECTED_CLASS_LIMIT = 25
AFFECTED_SOURCES = ('app/src/main/', 'app/src/zapstore/')
PACKAGE = re.compile(r'^package ([\w.]+)', re.MULTILINE)


def affected_classes(raw, base, head, edited, root=Path('.')):
    """Name the test classes outside `edited` with the strongest link to the changed production Kotlin."""
    changed = {}
    for path in (source.decode('utf-8') for source in raw.split(b'\0')[1::2]):
        source = root / path
        if path.startswith(AFFECTED_SOURCES) and path.endswith('.kt') and source.is_file():
            changed[path] = (source.read_text(encoding='utf-8'), touched_lines(base, head, path, root))
    if not changed:
        return []
    tests = {str(path.relative_to(root)): path.read_text(encoding='utf-8')
             for source_set in ('test', 'testZapstore')
             for path in (root / 'app/src' / source_set).rglob('*Test.kt')
             if not path.name.endswith('ScreenshotTest.kt')}  # The screenshot precheck runs these.
    classes = []
    for path in rank_tests(changed, tests):
        name = Path(path).stem
        package = PACKAGE.search(tests[path])
        if package and re.search(rf'^(?:internal )?class {name}\b', tests[path], re.MULTILINE):
            classes.append(f'{package[1]}.{name}')
    return [name for name in classes if name not in edited][:AFFECTED_CLASS_LIMIT]


def unverified_classes(classes, outcomes):
    """List selected classes without a passing case in their own or nested suites."""
    passed = {case.split('#', 1)[0].split('$', 1)[0] for case, results in outcomes.items()
              if 'passed' in results}
    return sorted(set(classes) - passed)


def effective_deadline(now, step_budget_s=16 * 60, job_deadline_env=None):
    """Clamp changed-JVM verification to JOB_DEADLINE_MONOTONIC when set so reports survive."""
    step_deadline = now + step_budget_s
    if not job_deadline_env:
        return step_deadline
    return min(step_deadline, float(job_deadline_env))


PREFETCH_MAX_BUDGET_S = 240
PREFETCH_MIN_BUDGET_S = 2
PREFETCH_CLEANUP_HEADROOM_S = 15
PREFETCH_DEFAULT_OUTER_TIMEOUT_S = 300


def prefetch_budgets(now, deadline):
    """Return (internal_budget_s, outer_timeout_s) so prefetch runs its own cleanup before timeout."""
    remaining = deadline - now
    budget = min(PREFETCH_MAX_BUDGET_S, int(remaining) - PREFETCH_CLEANUP_HEADROOM_S)
    if budget < PREFETCH_MIN_BUDGET_S:
        raise SystemExit('Insufficient job budget remaining for Robolectric prefetch')
    outer_timeout = min(float(PREFETCH_DEFAULT_OUTER_TIMEOUT_S), remaining)
    return budget, outer_timeout


def main():
    """Run the selected classes in one flavor and require fresh passing XML evidence."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base', required=True)
    parser.add_argument('--flavor', required=True, choices=('Zapstore', 'Play'))
    args = parser.parse_args()
    head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
    raw = complete_diff('pull_request', args.base, head)
    if raw is None or supplemental_campaigns_diff(raw):
        parser.error('could not verify the prechecked PR diff')
    selected = changed_jvm_tests(raw)
    if selected is None:
        parser.error('changed JVM inputs require full validation')
    classes = sorted(selected[args.flavor])
    affected = []
    if args.flavor == AFFECTED_FLAVOR:
        affected = affected_classes(raw, args.base, head, classes)
    if not classes and not affected:
        print(f'No changed or affected JVM test classes for {args.flavor}')
        return

    variant = f'Dev{args.flavor}DebugUnitTest'
    filters = [item for name in classes + affected for item in ('--tests', name)]
    print(f'Verifying {len(classes)} changed and {len(affected)} affected JVM classes for {args.flavor}', flush=True)
    if affected:
        print('Affected classes that this PR did not edit. A failure here can also come from develop:\n  '
              + '\n  '.join(affected), flush=True)
    now = time.monotonic()
    deadline = effective_deadline(now, job_deadline_env=os.environ.get('JOB_DEADLINE_MONOTONIC'))
    prefetch_budget, prefetch_timeout = prefetch_budgets(now, deadline)
    subprocess.run(
        ['./scripts/prefetch-robolectric-android-all.sh'],
        check=True,
        timeout=prefetch_timeout,
        env={**os.environ, 'ROBOLECTRIC_PREFETCH_BUDGET_SECONDS': str(prefetch_budget)},
    )
    subprocess.run([
        'python3', 'scripts/run_unit_tests_with_diagnostics.py', '--',
        './gradlew', f':app:test{variant}', *filters,
        '-Proborazzi.test.verify=true', '--build-cache', '--profile', '--no-daemon', '--stacktrace',
    ], check=True, env={**os.environ, 'UNIT_TEST_DEADLINE_MONOTONIC': str(deadline)})
    missing = unverified_classes(classes, case_outcomes(Path(f'app/build/test-results/test{variant}')))
    if missing:
        raise SystemExit('No passing JVM test result for ' + ', '.join(missing))


if __name__ == '__main__':
    main()
