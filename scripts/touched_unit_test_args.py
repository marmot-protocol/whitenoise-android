#!/usr/bin/env python3
"""Print Gradle `--tests` arguments for the Zapstore unit-test classes a PR touched.

Usage: touched_unit_test_args.py PATHS_FILE

PATHS_FILE lists the paths a PR changed, one per line (`git diff --name-only --no-renames`).
Each Kotlin file in a unit-test source set that `testDevZapstoreDebugUnitTest` compiles and
that still exists in the checkout selects every top-level class whose declaration block
contains `@Test`, by fully qualified name, so a file with several test classes runs them all.
Deleted files, helpers without `@Test` and abstract or sealed classes select nothing, so a PR
that touches only those cannot fail Gradle's "No tests found" check.

Arguments go to stdout, one per line; a log of what was selected goes to stderr.
"""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# The unit-test source sets of the devZapstoreDebug variant, from general to specific.
ZAPSTORE_UNIT_TEST_SOURCE_SETS = frozenset({
    'test', 'testDev', 'testZapstore', 'testDebug',
    'testDevZapstore', 'testDevDebug', 'testZapstoreDebug', 'testDevZapstoreDebug',
})
PACKAGE = re.compile(r'^package\s+([\w.]+)', re.MULTILINE)
# A top-level class declaration starts in column 0; nested declarations are indented.
TOP_LEVEL_CLASS = re.compile(
    r'^((?:(?:public|internal|private|open|abstract|sealed|data|inner|value|enum|annotation)\s+)*)class\s+(\w+)',
    re.MULTILINE,
)
TOP_LEVEL_DECLARATION = re.compile(
    r'^(?:(?:public|internal|private|protected|open|abstract|sealed|data|inner|value|enum|annotation|'
    r'const|inline|fun|tailrec|suspend|operator|infix|external|override|lateinit)\s+)*'
    r'(?:class|interface|object|fun|val|var|typealias)\b',
    re.MULTILINE,
)
TEST_ANNOTATION = re.compile(r'@Test\b')
NOT_RUNNABLE = frozenset({'abstract', 'sealed', 'enum', 'annotation'})


def unit_test_source(path):
    """Return True when PATH is a Kotlin source in a Zapstore unit-test source set."""
    parts = Path(path).parts
    return (len(parts) > 3 and parts[:2] == ('app', 'src') and parts[2] in ZAPSTORE_UNIT_TEST_SOURCE_SETS
            and Path(path).suffix == '.kt')


def test_classes(text):
    """Return the fully qualified top-level classes in one Kotlin source that declare a test."""
    package = PACKAGE.search(text)
    prefix = f'{package.group(1)}.' if package else ''
    starts = sorted(match.start() for match in TOP_LEVEL_DECLARATION.finditer(text))
    classes = []
    for match in TOP_LEVEL_CLASS.finditer(text):
        if NOT_RUNNABLE & set(match.group(1).split()):
            continue
        end = next((start for start in starts if start > match.start()), len(text))
        if TEST_ANNOTATION.search(text, match.end(), end):
            classes.append(prefix + match.group(2))
    return classes


def touched_test_classes(touched, root=ROOT):
    """Return (selected class names, log lines) for the touched paths, in path order."""
    selected, log = [], []
    for raw in touched:
        path = raw.strip()
        if not path or not unit_test_source(path):
            continue
        source = root / path
        if not source.is_file():
            log.append(f'skip {path}: deleted')
            continue
        classes = test_classes(source.read_text(encoding='utf-8'))
        if not classes:
            log.append(f'skip {path}: no runnable @Test class')
        for name in classes:
            if name not in selected:
                selected.append(name)
                log.append(f'run {name} ({path})')
    return selected, log


def main(argv=None, root=ROOT, out=sys.stdout, err=sys.stderr):
    """Print the `--tests` arguments for the touched classes and return a process exit status."""
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        print(__doc__.split('\n\n', 2)[1], file=err)
        return 2
    selected, log = touched_test_classes(Path(argv[0]).read_text().splitlines(), root)
    for line in log:
        print(f'touched unit tests: {line}', file=err)
    print(f'touched unit tests: {len(selected)} class(es) selected', file=err)
    for name in selected:
        print(f'--tests\n{name}', file=out)
    return 0


if __name__ == '__main__':
    sys.exit(main())
