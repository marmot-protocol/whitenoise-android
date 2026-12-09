#!/usr/bin/env python3
"""Write config/unit-test-shard-weights.tsv from JUnit XML reports of one complete unit suite.

Usage: update_unit_test_shard_weights.py REPORT_DIR... [--output PATH]

Pass the extracted android-ci-reports-Zapstore-* artifacts of a green run. Each top-level test
class gets its measured seconds, nested classes included, so the Gradle shard filter can pack
the longest classes first.
"""
import argparse
import pathlib
import sys
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
HEADER = '# Top-level unit test class<TAB>seconds; regenerate with scripts/update_unit_test_shard_weights.py\n'


def class_seconds(report_dirs):
    seconds = {}
    for directory in report_dirs:
        for report in pathlib.Path(directory).rglob('TEST-*.xml'):
            suite = ET.parse(report).getroot()
            owner = suite.get('name', '').split('$', 1)[0].replace('.', '/')
            if owner:
                seconds[owner] = seconds.get(owner, 0.0) + float(suite.get('time') or 0)
    return seconds


def render(seconds):
    rows = (f'{owner}\t{max(value, 0.1):.1f}\n' for owner, value in sorted(seconds.items()))
    return HEADER + ''.join(rows)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('reports', nargs='+')
    parser.add_argument('--output', default=str(ROOT / 'config/unit-test-shard-weights.tsv'))
    args = parser.parse_args(argv)
    seconds = class_seconds(args.reports)
    if not seconds:
        print('no JUnit XML reports found', file=sys.stderr)
        return 1
    pathlib.Path(args.output).write_text(render(seconds))
    print(f'{len(seconds)} classes, {sum(seconds.values()):.0f} s')
    return 0


if __name__ == '__main__':
    sys.exit(main())
