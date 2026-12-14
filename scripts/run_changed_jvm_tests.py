#!/usr/bin/env python3
"""Verify the changed JVM test classes for one Android distribution."""

import argparse
import os
from pathlib import Path
import subprocess
import time

from scripts.check_ci_changes import changed_jvm_tests, complete_diff, supplemental_campaigns_diff
from scripts.check_instrumented_required_cases import case_outcomes


def unverified_classes(classes, outcomes):
    """List selected classes without a passing case in their own or nested suites."""
    passed = {case.split('#', 1)[0].split('$', 1)[0] for case, results in outcomes.items()
              if 'passed' in results}
    return sorted(set(classes) - passed)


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
    if not classes:
        print(f'No changed JVM test classes for {args.flavor}')
        return

    variant = f'Dev{args.flavor}DebugUnitTest'
    filters = [item for name in classes for item in ('--tests', name)]
    print(f'Verifying {len(classes)} changed JVM classes for {args.flavor}', flush=True)
    deadline = time.monotonic() + 16 * 60
    subprocess.run(['./scripts/prefetch-robolectric-android-all.sh'], check=True, timeout=300)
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
