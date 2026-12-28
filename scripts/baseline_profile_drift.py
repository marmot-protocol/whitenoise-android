#!/usr/bin/env python3
"""Report how many app method rules in the committed Baseline Profile no longer name a method in an APK.

Profile rules name methods by exact signature, and Compose appends a hash of the parameter types to
composables that take inline-class parameters (`ComposerBar-uw92nbY`). A parameter change therefore
renames the method, and its old rule silently stops matching. ART ignores unmatched rules, so the code
they used to cover is interpreted and JIT-compiled again, while every existing check still passes.

The hand-written package rules in app/src/main/baseline-prof.txt survive a parameter change but not a
moved or renamed package, so each of them must still match a method. Each also needs the `H` flag, because
ART compiles only hot methods ahead of time.

Run it on unminified D8 output (devZapstoreBenchmarkRelease), whose names match the source profile.
"""
import argparse
from collections import Counter
from pathlib import Path
import re
import sys
import zipfile

if __package__ in (None, ''):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from scripts.dex_method_budget import BudgetInputError, DexFile, MAX_DEX_BYTES, dex_entry_order  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_PROFILE = REPO_ROOT / 'app/src/main/generated/baselineProfiles/baseline-prof.txt'
DEFAULT_PACKAGE_RULES = REPO_ROOT / 'app/src/main/baseline-prof.txt'
DEFAULT_PREFIX = 'Ldev/ipf/whitenoise/'
DEFAULT_MAX_STALE_PERCENT = 10.0
RULE = re.compile(r'^([HSP]*)(L[^;]+;)(?:->([^(]+)(\(.*))?$')
SYNTHETIC_MARKER = '$$ExternalSynthetic'
EXIT_DRIFT = 1
EXIT_INPUT = 2


def read_apk_methods(apk):
    """Return the defined method identities and their names per class across every classesN.dex."""
    try:
        archive = zipfile.ZipFile(apk)
    except (OSError, zipfile.BadZipFile) as error:
        raise BudgetInputError(f'{apk}: not a readable APK') from error
    with archive:
        entries = sorted((info for info in archive.infolist() if re.fullmatch(r'classes\d*\.dex', info.filename)),
                         key=lambda info: dex_entry_order(info.filename))
        if not entries:
            raise BudgetInputError(f'{apk}: contains no classes*.dex')
        if any(info.file_size > MAX_DEX_BYTES for info in entries):
            raise BudgetInputError(f'{apk}: a DEX entry exceeds {MAX_DEX_BYTES} bytes')
        identities, names = set(), set()
        for info in entries:
            for method in DexFile(archive.read(info.filename), info.filename).methods(include_abstract=True):
                identities.add(f'{method["class"]}->{method["name"]}{method["proto"]}')
                names.add(f'{method["class"]}->{method["name"]}')
    return identities, names


def classify(profile_lines, identities, names, prefix):
    """Count the prefix's method rules as current, renamed or gone; synthetic and wildcard rules are skipped."""
    counts = Counter()
    stale_by_class = Counter()
    examples = []
    for line in profile_lines:
        match = RULE.match(line.strip())
        if not match or match.group(3) is None or not match.group(2).startswith(prefix):
            continue
        _flags, owner, name, descriptor = match.groups()
        if SYNTHETIC_MARKER in owner:
            counts['synthetic'] += 1
            continue
        if '*' in owner or '*' in name or '?' in owner or '?' in name:
            counts['wildcard'] += 1
            continue
        if f'{owner}->{name}{descriptor}' in identities:
            counts['current'] += 1
            continue
        counts['signature_changed' if f'{owner}->{name}' in names else 'gone'] += 1
        stale_by_class[owner] += 1
        if len(examples) < 10:
            examples.append(f'{owner}->{name}')
    return counts, stale_by_class, examples


def rule_pattern(rule):
    """Compile a wildcard rule: `**` matches anything, `*` and `?` stay within one package level."""
    wildcards = {'**': '.*', '*': '[^/]*', '?': '[^/]'}
    return re.compile(''.join(wildcards.get(part) or re.escape(part) for part in re.split(r'(\*\*|\*|\?)', rule)))


def unmatched_package_rules(profile_lines, identities):
    """Return the hand-written rules that match no method in the APK."""
    rules = [line.strip() for line in profile_lines if line.strip() and not line.lstrip().startswith('#')]
    patterns = [(rule, rule_pattern(re.sub(r'^[HSP]+(?=L)', '', rule))) for rule in rules]
    return [rule for rule, pattern in patterns if not any(map(pattern.fullmatch, identities))]


def cold_package_rules(profile_lines):
    """Return the hand-written method rules without the `H` flag, whose methods ART leaves uncompiled."""
    matches = [RULE.match(line.strip()) for line in profile_lines]
    return [match.group(0) for match in matches if match and match.group(3) and 'H' not in match.group(1)]


def stale_percent(counts):
    """Share of checked method rules that no longer match, as a percentage."""
    stale = counts['gone'] + counts['signature_changed']
    checked = stale + counts['current']
    return 100.0 * stale / checked if checked else 0.0


def display_path(path):
    """Show a path relative to the repository when it lies inside it."""
    try:
        return str(path.resolve().relative_to(REPO_ROOT))
    except ValueError:
        return str(path)


def markdown_report(counts, stale_by_class, examples, percent, limit, profile, prefix):
    """Render the drift summary for the step summary and the console."""
    stale = counts['gone'] + counts['signature_changed']
    lines = [
        '### Baseline Profile drift',
        '',
        f'Checked the method rules for classes under `{prefix}` in `{display_path(profile)}`.',
        '',
        f'{stale} of {stale + counts["current"]} app method rules ({percent:.1f}%) name no method in this APK '
        f'(limit {limit:g}%): {counts["gone"]} gone, {counts["signature_changed"]} with a changed signature.',
        f'Skipped: {counts["synthetic"]} `{SYNTHETIC_MARKER}` rules, {counts["wildcard"]} wildcard rules.',
    ]
    if stale_by_class:
        lines += ['', '| Class | Stale rules |', '| --- | --- |']
        lines += [f'| `{owner}` | {count} |' for owner, count in stale_by_class.most_common(10)]
    if examples:
        lines += ['', 'First stale rules:', ''] + [f'- `{example}`' for example in examples]
    if percent > limit:
        lines += ['', 'Regenerate the profiles as described in docs/performance.md.']
    return '\n'.join(lines) + '\n'


def parse_args(argv):
    """Read the APK, the profiles to check against it and the drift limit."""
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--apk', required=True, type=Path, help='unminified APK to compare against')
    parser.add_argument('--profile', type=Path, default=DEFAULT_PROFILE, help='committed Baseline Profile')
    parser.add_argument('--package-rules', type=Path, default=DEFAULT_PACKAGE_RULES,
                        help='hand-written wildcard rules, each of which must match a method')
    parser.add_argument('--prefix', default=DEFAULT_PREFIX, help='class descriptor prefix of app code')
    parser.add_argument('--max-stale-percent', type=float, default=DEFAULT_MAX_STALE_PERCENT)
    parser.add_argument('--summary', type=Path, help='append the Markdown report to this file')
    return parser.parse_args(argv)


def main(argv=None):
    """Run the check and return its exit code; unreadable inputs and unusable package rules are input errors."""
    args = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        if not args.profile.is_file():
            raise BudgetInputError(f'{args.profile}: profile not found')
        package_rules = args.package_rules.read_text().splitlines()
        identities, names = read_apk_methods(args.apk)
        counts, stale_by_class, examples = classify(args.profile.read_text().splitlines(), identities, names,
                                                    args.prefix)
    except (BudgetInputError, OSError, UnicodeDecodeError) as error:
        print(f'Baseline Profile drift: {error}', file=sys.stderr)
        return EXIT_INPUT
    if not counts['current']:
        print(f'Baseline Profile drift: no {args.prefix} method rule matches {args.apk}; '
              'is it minified or the wrong APK?', file=sys.stderr)
        return EXIT_INPUT
    cold = cold_package_rules(package_rules)
    if cold:
        print(f'Baseline Profile drift: rules in {display_path(args.package_rules)} have no H flag, so their methods '
              f'are not compiled ahead of time: {", ".join(cold)}', file=sys.stderr)
        return EXIT_INPUT
    unmatched = unmatched_package_rules(package_rules, identities)
    if unmatched:
        print(f'Baseline Profile drift: rules in {display_path(args.package_rules)} match no method, so their code '
              f'is no longer compiled ahead of time. Point them at its new package: {", ".join(unmatched)}',
              file=sys.stderr)
        return EXIT_INPUT
    percent = stale_percent(counts)
    report = markdown_report(counts, stale_by_class, examples, percent, args.max_stale_percent, args.profile,
                             args.prefix)
    print(report, end='')
    if args.summary:
        with args.summary.open('a') as stream:
            stream.write(report)
    return EXIT_DRIFT if percent > args.max_stale_percent else 0


if __name__ == '__main__':
    # CI reads exit 1 as measured drift and only warns on it outside nightly runs, so any other
    # failure must exit with the input-error status that fails every event.
    try:
        sys.exit(main())
    except Exception as error:  # noqa: BLE001
        print(f'Baseline Profile drift: {error!r}', file=sys.stderr)
        sys.exit(EXIT_INPUT)
