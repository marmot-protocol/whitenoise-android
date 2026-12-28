#!/usr/bin/env python3
"""Name each failed connected test in the job log, with the first line of its failure.

Usage: report_instrumented_failures.py RESULTS_DIR...

Each RESULTS_DIR is searched recursively for the JUnit XML that connected Android
test tasks write. This only explains a run that has already failed, so it always
exits 0. A missing or unreadable report is printed as such, never as a pass.
"""

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

MAX_LINE = 300


def first_line(node):
    """Return the first non-blank line of a failure, printable and at most MAX_LINE long."""
    for text in (node.get('message'), node.text):
        for line in (text or '').splitlines():
            line = re.sub(r'[\x00-\x1f\x7f]+', ' ', line).strip()
            if line:
                return line if len(line) <= MAX_LINE else line[:MAX_LINE - 3] + '...'
    return 'no failure text in the report'


def read_report(path):
    """Return a JUnit report's test case count and its failed cases with their first failure line."""
    cases = list(ET.parse(path).getroot().iter('testcase'))
    failed = []
    for case in cases:
        problems = [node for node in case if node.tag in ('failure', 'error')]
        if problems:
            name = f"{case.get('classname') or 'unknown class'}#{case.get('name') or 'unknown method'}"
            failed.append((name, first_line(problems[0])))
    return len(cases), failed


def describe(results_dir):
    """Return the log lines and the failed case count for one results directory."""
    paths = sorted(results_dir.rglob('*.xml'))
    if not paths:
        return [f'{results_dir}: no JUnit report found, so its tests did not start or did not finish'], 0
    lines, total = [], 0
    for path in paths:
        try:
            cases, failed = read_report(path)
        except (ET.ParseError, OSError, ValueError, LookupError) as error:
            lines.append(f'{path}: unreadable JUnit report, failures may be missing here: {error}')
            continue
        lines.append(f'{path}: {len(failed)} failed of {cases} reported test cases')
        lines += [f'FAILED {name}: {reason}' for name, reason in failed]
        total += len(failed)
    return lines, total


def main(argv=None, out=sys.stdout):
    """Print the failures under every results directory and return 0 whatever they contain."""
    parser = argparse.ArgumentParser(description=__doc__.split('\n', 1)[0])
    parser.add_argument('results_dirs', type=Path, nargs='+')
    args = parser.parse_args(argv)
    total = 0
    for results_dir in args.results_dirs:
        lines, failed = describe(results_dir)
        total += failed
        for line in lines:
            print(line, file=out)
    if not total:
        print('No report names a failed test. See the log of the failed test step for the cause.', file=out)
    return 0


if __name__ == '__main__':
    sys.exit(main())
