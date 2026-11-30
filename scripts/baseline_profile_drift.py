#!/usr/bin/env python3
"""Report how many app method rules in the committed Baseline Profile no longer name a method in an APK.

Profile rules name methods by exact signature, and Compose appends a hash of the parameter types to
composables that take inline-class parameters (`ComposerBar-uw92nbY`). A parameter change therefore
renames the method, and its old rule silently stops matching. ART ignores unmatched rules, so the code
they used to cover is interpreted and JIT-compiled again, while every existing check still passes.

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

from scripts.dex_method_budget import (BudgetInputError, DexFile, MAX_DEX_BYTES,  # noqa: E402
                                       dex_entry_order, read_uleb128)

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_PROFILE = REPO_ROOT / 'app/src/main/generated/baselineProfiles/baseline-prof.txt'
DEFAULT_PREFIX = 'Ldev/ipf/whitenoise/'
DEFAULT_MAX_STALE_PERCENT = 10.0
RULE = re.compile(r'^([HSP]*)(L[^;]+;)(?:->([^(]+)(\(.*))?$')
SYNTHETIC_MARKER = '$$ExternalSynthetic'
EXIT_DRIFT = 1
EXIT_INPUT = 2


def defined_methods(dex):
    """Yield (class, name, descriptor) for every method a DEX file defines, abstract and native included."""
    for class_index in range(dex.class_count):
        base = dex.class_offset + class_index * 32
        owner = dex.type_descriptor(dex.u4(base))
        class_data = dex.u4(base + 24)
        if not class_data:
            continue
        offset = class_data
        counts = []
        for _ in range(4):
            value, offset = read_uleb128(dex.data, offset)
            counts.append(value)
        for _ in range(2 * (counts[0] + counts[1])):
            _value, offset = read_uleb128(dex.data, offset)
        for method_total in counts[2:]:
            method_index = 0
            for _ in range(method_total):
                diff, offset = read_uleb128(dex.data, offset)
                _flags, offset = read_uleb128(dex.data, offset)
                _code, offset = read_uleb128(dex.data, offset)
                method_index += diff
                if method_index >= dex.method_count:
                    raise dex.error(f'method index {method_index} is out of range')
                method_base = dex.method_offset + method_index * 8
                yield owner, dex.string(dex.u4(method_base + 4)), dex.proto_descriptor(dex.u2(method_base + 2))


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
            for owner, name, descriptor in defined_methods(DexFile(archive.read(info.filename), info.filename)):
                identities.add(f'{owner}->{name}{descriptor}')
                names.add(f'{owner}->{name}')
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


def stale_percent(counts):
    """Share of checked method rules that no longer match, as a percentage."""
    stale = counts['gone'] + counts['signature_changed']
    checked = stale + counts['current']
    return 100.0 * stale / checked if checked else 0.0


def markdown_report(counts, stale_by_class, examples, percent, limit):
    """Render the drift summary for the step summary and the console."""
    stale = counts['gone'] + counts['signature_changed']
    lines = [
        '### Baseline Profile drift',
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
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--apk', required=True, type=Path, help='unminified APK to compare against')
    parser.add_argument('--profile', type=Path, default=DEFAULT_PROFILE, help='committed Baseline Profile')
    parser.add_argument('--prefix', default=DEFAULT_PREFIX, help='class descriptor prefix of app code')
    parser.add_argument('--max-stale-percent', type=float, default=DEFAULT_MAX_STALE_PERCENT)
    parser.add_argument('--summary', type=Path, help='append the Markdown report to this file')
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        if not args.profile.is_file():
            raise BudgetInputError(f'{args.profile}: profile not found')
        identities, names = read_apk_methods(args.apk)
        counts, stale_by_class, examples = classify(args.profile.read_text().splitlines(), identities, names,
                                                    args.prefix)
    except BudgetInputError as error:
        print(f'Baseline Profile drift: {error}', file=sys.stderr)
        return EXIT_INPUT
    if not counts['current']:
        print(f'Baseline Profile drift: no {args.prefix} method rule matches {args.apk}; '
              'is it minified or the wrong APK?', file=sys.stderr)
        return EXIT_INPUT
    percent = stale_percent(counts)
    report = markdown_report(counts, stale_by_class, examples, percent, args.max_stale_percent)
    print(report, end='')
    if args.summary:
        with args.summary.open('a') as stream:
            stream.write(report)
    return EXIT_DRIFT if percent > args.max_stale_percent else 0


if __name__ == '__main__':
    sys.exit(main())
