#!/usr/bin/env python3
"""Keep every committed Roborazzi golden owned by the curated screenshot CI selection.

The registry in config/screenshot-baseline-owners.txt lists the Gradle `--tests`
filters the PR precheck unit shards run. This script has four modes:

* no arguments: static consistency check for the tooling job. Every registry filter
  must resolve to an existing capturing test, and every unit-test class that calls
  captureRoboImage must be selected (or declared `diagnostic:`). Every literal golden
  path a capturing class names must have a committed PNG, as must every path a String
  helper builds from the literal arguments of its calls (`capture("dark")` with
  `"src/test/snapshots/$name.png"`). Paths computed any other way are left to the
  verification run, which fails on a missing golden. No capturing class may
  derive a golden path from another (for example with `.replace(".png", ...)`).
* --gradle-test-args: print the filters as `--tests` arguments, one per line, for
  the PR precheck unit shards to pass to Gradle.
* --touched-class-args FILE: FILE lists the paths a PR changed. Print `--tests`
  arguments that run whole each class the registry selects only by method and whose
  source the PR touched. A capture added beside the registered methods has no filter,
  so this separate run is what fails while its golden is missing. It runs after the
  registry run, whose summary stays the coverage evidence for --results.
* --results SUMMARY [SUMMARY ...]: after a verification run, require that Roborazzi
  compared every PNG committed under app/src/test/snapshots/ (subdirectories included,
  matched by relative path) in at least one summary
  (sharded runs pass one per shard), so a golden whose owner is no longer
  selected fails instead of silently going unverified.
"""

import argparse
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REGISTRY = Path('config/screenshot-baseline-owners.txt')
SNAPSHOTS = Path('app/src/test/snapshots')
TEST_SOURCE_GLOB = 'app/src/test*/**/*.kt'
SUFFIX_FILTER = re.compile(r'^\*([A-Z]\w*)$')
CLASS_FILTER = re.compile(r'^\*\.([A-Z]\w*)$')
METHOD_FILTER = re.compile(r'^\*\.([A-Z]\w*)\.(\w+)$')
TEST_METHOD = re.compile(r'@Test\b(?:\s*(?://[^\n]*|@\w+(?:\([^)]*\))?))*\s*(?:\w+\s+)*fun\s+(\w+)\s*\(')
COMPARED_TYPES = frozenset({'unchanged', 'changed'})
LITERAL_GOLDEN = re.compile(r'"(?:app/)?src/test/snapshots/([^"$]+\.png)"')
DERIVED_GOLDEN = re.compile(r'\.(?:replace|removeSuffix|substringBefore(?:Last)?)\(\s*"\.png"')
# A golden path with one `$name` or `${name}` template, and the String helper parameter it may come from.
TEMPLATE_GOLDEN = re.compile(r'"(?:app/)?src/test/snapshots/([^"$]*)\$\{?(\w+)\}?([^"$]*\.png)"')
STRING_HELPER = re.compile(r'\bfun\s+(\w+)\s*\(\s*(\w+)\s*:\s*String\b')
CONDITIONAL_PATH = re.compile(r'\s*\.take(?:If|Unless)\b')


def parse_registry(text):
    """Return (owner filters, diagnostic class names) and reject malformed or duplicate lines."""
    filters, diagnostics, problems = [], [], []
    for number, raw in enumerate(text.splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith('#'):
            continue
        if line.startswith('diagnostic:'):
            diagnostics.append(line.split(':', 1)[1].strip())
            continue
        if not (SUFFIX_FILTER.match(line) or CLASS_FILTER.match(line) or METHOD_FILTER.match(line)):
            problems.append(f'line {number}: unsupported filter {line!r}')
        elif line in filters:
            problems.append(f'line {number}: duplicate filter {line!r}')
        filters.append(line)
    return filters, diagnostics, problems


def test_sources(root):
    """Map each unit-test file's class name to its path, across every unit-test source set."""
    sources = {}
    for path in sorted(root.glob(TEST_SOURCE_GLOB)):
        sources.setdefault(path.stem, []).append(path)
    return sources


def test_methods(text):
    """Return the names of the JUnit @Test methods declared in one Kotlin source."""
    return set(TEST_METHOD.findall(text))


def selected_classes(filters, class_names):
    """Return the class names that at least one registry filter selects."""
    selected = set()
    for owner in filters:
        suffix = SUFFIX_FILTER.match(owner)
        if suffix:
            selected.update(name for name in class_names if name.endswith(suffix.group(1)))
            continue
        exact = CLASS_FILTER.match(owner) or METHOD_FILTER.match(owner)
        if exact:
            selected.add(exact.group(1))
    return selected


def resolve_filter(owner, sources):
    """Return a problem description when a filter selects no capturing test, else None."""
    suffix = SUFFIX_FILTER.match(owner)
    if suffix:
        matches = [name for name in sources if name.endswith(suffix.group(1))]
        return None if matches else f'{owner} selects no unit-test class'
    exact = CLASS_FILTER.match(owner) or METHOD_FILTER.match(owner)
    if exact is None:
        return None
    paths = sources.get(exact.group(1), [])
    if len(paths) != 1:
        return f'{owner} must name exactly one unit-test class, found {len(paths)}'
    text = paths[0].read_text()
    if 'captureRoboImage' not in text:
        return f'{owner} names a class that captures no Roborazzi image'
    if exact.re is METHOD_FILTER and exact.group(2) not in test_methods(text):
        return f'{owner} names no @Test method in {paths[0].name}'
    return None


def static_problems(root, registry_text):
    """Check the registry against the unit-test sources without running Gradle."""
    filters, diagnostics, problems = parse_registry(registry_text)
    sources = test_sources(root)
    for owner in filters:
        problem = resolve_filter(owner, sources)
        if problem:
            problems.append(problem)
    capturing = {
        name for name, paths in sources.items()
        if any('captureRoboImage(' in path.read_text() for path in paths)
    }
    selected = selected_classes(filters, sources)
    for name in sorted(set(diagnostics) - capturing):
        problems.append(f'diagnostic:{name} does not capture a Roborazzi image')
    for name in sorted(set(diagnostics) & selected):
        problems.append(f'{name} is both a golden owner and diagnostic-only')
    problems.extend(golden_path_problems(root, sources, capturing))
    for name in sorted(capturing - selected - set(diagnostics)):
        problems.append(
            f'{name} calls captureRoboImage but is not selected; add its golden-producing tests to '
            f'{REGISTRY} (or mark it diagnostic: when it owns no committed golden)'
        )
    return problems


def golden_path_problems(root, sources, capturing):
    """Report literal golden paths without a committed PNG and golden paths built from another path."""
    problems = []
    for name in sorted(capturing):
        for path in sources[name]:
            text = path.read_text()
            if DERIVED_GOLDEN.search(text):
                problems.append(f'{name} derives a golden path from another; pass each golden as a literal path')
            for golden in sorted(set(LITERAL_GOLDEN.findall(text)) | helper_goldens(text)):
                if not (root / SNAPSHOTS / golden).is_file():
                    problems.append(f'{name} records {golden}, which has no committed PNG under {SNAPSHOTS}')
    return problems


def helper_goldens(text):
    """Resolve golden paths a String helper builds from its first parameter, such as `"$name.png"`.

    Each call to the helper in the same source must pass a string literal there, so `capture("dark")` names
    dark.png. A helper with any other caller, or a capture it makes only conditionally (`if (record)` on the
    same line, `.takeIf` or `.takeUnless` after the path), is left to the verification run, which fails on a
    missing golden.
    """
    goldens = set()
    for match in TEMPLATE_GOLDEN.finditer(text):
        prefix, parameter, suffix = match.groups()
        line = text[text.rfind('\n', 0, match.start()) + 1:match.start()]
        if re.search(r'\bif\s*\(', line) or CONDITIONAL_PATH.match(text, match.end()):
            continue
        helpers = [helper for helper in STRING_HELPER.finditer(text, 0, match.start()) if helper[2] == parameter]
        if not helpers:
            continue
        name = helpers[-1][1]
        calls = re.findall(rf'(?<!fun )\b{name}\(\s*([^,)]*)', text)
        literals = [re.fullmatch(r'"([^"$\\]+)"', call.strip()) for call in calls]
        if calls and all(literals):
            goldens.update(f'{prefix}{literal[1]}{suffix}' for literal in literals)
    return goldens


def gradle_test_args(registry_text):
    """Return the Gradle arguments that select exactly the registered owners."""
    filters, _, problems = parse_registry(registry_text)
    if problems or not filters:
        raise ValueError('; '.join(problems) or 'registry selects no owners')
    args = []
    for owner in filters:
        args.extend(('--tests', owner))
    return args


def touched_class_args(registry_text, touched):
    """Return `--tests` arguments that run whole the touched classes registered only by method."""
    filters, _, problems = parse_registry(registry_text)
    if problems:
        raise ValueError('; '.join(problems))
    touched_classes = set()
    for raw in touched:
        path = Path(raw.strip())
        parts = path.parts
        if len(parts) > 3 and parts[:2] == ('app', 'src') and parts[2].startswith('test') and path.suffix == '.kt':
            touched_classes.add(path.stem)
    whole = selected_classes([owner for owner in filters if not METHOD_FILTER.match(owner)], touched_classes)
    args = []
    for owner in filters:
        method = METHOD_FILTER.match(owner)
        name = method and method.group(1)
        if name in touched_classes - whole and f'*.{name}' not in args:
            args.extend(('--tests', f'*.{name}'))
    return args


def golden_relative_path(path, snapshots_dir):
    """Return a golden's POSIX path below the snapshots directory, or None outside it."""
    parts, anchor = Path(path).parts, snapshots_dir.parts
    for start in range(len(parts) - len(anchor) - 1, -1, -1):
        if parts[start:start + len(anchor)] == anchor:
            return Path(*parts[start + len(anchor):]).as_posix()
    return None


def compared_goldens(summary, snapshots_dir):
    """Return the committed-golden paths, relative to the snapshots directory, a summary compared."""
    compared = set()
    for result in summary.get('results', []):
        if result.get('type') not in COMPARED_TYPES:
            continue
        relative = golden_relative_path(result.get('golden_file_path', ''), snapshots_dir)
        if relative:
            compared.add(relative)
    return compared


def results_problems(root, *summaries):
    """Report committed PNG goldens that no summary from a verification run compared.

    Goldens are matched by their path below the snapshots directory, including subdirectories,
    so a nested golden never counts as compared because a same-named one elsewhere was.
    Sharded CI runs write one summary per shard, so a golden counts once any shard compared it.
    """
    snapshots = root / SNAPSHOTS
    committed = {path.relative_to(snapshots).as_posix() for path in snapshots.rglob('*.png')}
    if not committed:
        return [f'no committed goldens found under {SNAPSHOTS}']
    compared = set()
    for summary in summaries:
        compared |= compared_goldens(summary, SNAPSHOTS)
    missing = sorted(committed - compared)
    return [
        f'{name} was not compared; select the test that captures it in {REGISTRY}'
        for name in missing
    ]


def main(argv=None, root=ROOT, out=sys.stdout, err=sys.stderr):
    """Run the selected mode and return a process exit status."""
    parser = argparse.ArgumentParser(description=__doc__.split('\n', 1)[0])
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--gradle-test-args', action='store_true', help='print --tests arguments, one per line')
    mode.add_argument(
        '--touched-class-args', type=Path, metavar='FILE',
        help='print --tests arguments for the touched classes registered by method; FILE lists changed paths',
    )
    mode.add_argument(
        '--results', type=Path, nargs='+',
        help='Roborazzi results-summary.json files to check together for coverage (one per test shard)',
    )
    args = parser.parse_args(argv)
    registry_text = (root / REGISTRY).read_text()
    if args.gradle_test_args:
        try:
            print('\n'.join(gradle_test_args(registry_text)), file=out)
        except ValueError as error:
            print(f'screenshot owner registry: {error}', file=err)
            return 1
        return 0
    if args.touched_class_args:
        try:
            touched = touched_class_args(registry_text, args.touched_class_args.read_text().splitlines())
            if touched:
                print('\n'.join(touched), file=out)
        except ValueError as error:
            print(f'screenshot owner registry: {error}', file=err)
            return 1
        return 0
    if args.results:
        absent = [path for path in args.results if not path.is_file()]
        if absent:
            for path in absent:
                print(f'screenshot owner coverage: missing results summary {path}', file=err)
            return 1
        problems = results_problems(root, *(json.loads(path.read_text()) for path in args.results))
    else:
        problems = static_problems(root, registry_text)
    for problem in problems:
        print(f'screenshot owner: {problem}', file=err)
    if problems:
        return 1
    print('screenshot owners: every committed golden has a selected owner', file=out)
    return 0


if __name__ == '__main__':
    sys.exit(main())
