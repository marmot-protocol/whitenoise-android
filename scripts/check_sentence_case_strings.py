"""Check English strings for title case without Gradle.

Runs the rule from app/src/test/.../SentenceCaseStringsTest.kt on the English
`<string>` resources. The allow-lists, label length and patterns are read from
that test, so it stays the single place to edit them; the label logic below
mirrors its `titleCaseWords`, and scripts/test_check_sentence_case_strings.py
replays the test's own examples against this copy.

With --base, only strings that are new or changed since the base fail, so a
violation already on the base branch does not block unrelated changes. Files are
read from the git objects of --head.

Exit codes: 0 pass, 1 a string uses title case, 2 the check could not run.
"""
import argparse
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

SENTENCE_TEST = 'app/src/test/java/dev/ipf/whitenoise/android/SentenceCaseStringsTest.kt'
STRINGS_DIR = 'app/src/main/res/values/'
LISTED = 30
# A string literal (its text captured), a comment, or a parenthesis.
LITERAL_OR_COMMENT = re.compile(r'"(?P<text>(?:[^"\\\n]|\\.)*)"|//[^\n]*|/\*.*?\*/|[()]', re.S)


def git(*args):
    """Run git and return its decoded standard output."""
    return subprocess.check_output(['git', '-c', 'core.quotePath=false', *args],
                                   stderr=subprocess.PIPE).decode('utf-8', 'replace')


def rules_from(source):
    """Read the allow-lists, label length and patterns from the Kotlin test source."""
    def string_set(name):
        """Return the string literals in `val NAME = setOf(...)`, skipping comments inside it."""
        match = re.search(rf'val {name}\s*=\s*setOf\(', source)
        if not match:
            raise ValueError(f'{name} not found in {SENTENCE_TEST}')
        found, depth = set(), 1
        for part in LITERAL_OR_COMMENT.finditer(source, match.end()):
            if part['text'] is not None:
                found.add(part['text'])
            elif part[0] in '()':
                depth += 1 if part[0] == '(' else -1
                if not depth:
                    return found
        raise ValueError(f'{name} is not closed in {SENTENCE_TEST}')

    def pattern(name):
        """Compile the raw string in `val NAME = Regex(\"\"\"...\"\"\")` with Java's ASCII classes."""
        match = re.search(rf'val {name}\s*=\s*Regex\("""(.*?)"""\)', source, re.S)
        if not match:
            raise ValueError(f'{name} not found in {SENTENCE_TEST}')
        return re.compile(match.group(1), re.ASCII)

    length = re.search(r'MAX_LABEL_LENGTH\s*=\s*(\d+)', source)
    if not length or 'fun titleCaseWords' not in source:
        raise ValueError(f'MAX_LABEL_LENGTH or titleCaseWords not found in {SENTENCE_TEST}')
    return {
        'nouns': string_set('PROPER_NOUNS'),
        'allowed': string_set('ALLOWED_KEYS'),
        'max': int(length.group(1)),
        'markup': pattern('MARKUP'),
        'detail': pattern('DETAIL_BREAK'),
        'segment': pattern('SEGMENT_BREAK'),
        'word': pattern('WORD'),
    }


def title_case_words(text, rules):
    """Return capitalised words after each short label segment's first word, as the Kotlin test does."""
    # Inline markup such as <b> is not a word, so the first word is the first word of the visible text.
    label = rules['detail'].split(rules['markup'].sub('', text), maxsplit=1)[0]
    found = []
    for segment in rules['segment'].split(label):
        # Kotlin String.length counts UTF-16 code units.
        if len(segment.encode('utf-16-le')) // 2 > rules['max']:
            continue
        for word in rules['word'].findall(segment)[1:]:
            noun = word.removesuffix('’s').removesuffix("'s")
            if len(word) > 1 and word[0].isupper() and not word[1].isupper() and noun not in rules['nouns']:
                found.append(word)
    return found


def english_strings(rev):
    """Map each English `<string>` name to its trimmed text at `rev`, in the test's file order."""
    listing = git('ls-tree', '-z', '--name-only', rev, STRINGS_DIR).split('\0')[:-1]
    strings = {}
    for path in sorted(name for name in listing if name.endswith('.xml')):
        root = ET.fromstring(git('show', f'{rev}:{path}').encode('utf-8'))
        for node in root.iter('string'):
            strings[node.get('name', '')] = ''.join(node.itertext()).strip()
    return strings


def violations(strings, rules):
    """Return {name: (text, words)} for strings outside the allow-list that use title case."""
    found = {}
    for name, text in strings.items():
        if name in rules['allowed']:
            continue
        words = title_case_words(text, rules)
        if words:
            found[name] = (text, words)
    return found


def main(argv=None):
    """Check the English strings at --head, failing only on new or changed ones when --base is given."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--base', help='fail only for strings new or changed since this commit')
    parser.add_argument('--head', default='HEAD', help='commit to check (default HEAD)')
    args = parser.parse_args(argv)
    try:
        rules = rules_from(git('show', f'{args.head}:{SENTENCE_TEST}'))
        strings = english_strings(args.head)
        before = english_strings(args.base) if args.base else {}
    except (ValueError, ET.ParseError, subprocess.CalledProcessError) as error:
        detail = error.stderr.decode(errors='replace').strip() if isinstance(error, subprocess.CalledProcessError) else error
        print(f'Could not run the sentence case check: {detail}', file=sys.stderr)
        return 2
    found = violations(strings, rules)
    new = {name: hit for name, hit in found.items() if not args.base or before.get(name) != hit[0]}
    existing = sorted(set(found) - set(new))
    if existing:
        print(f'Already on the base, not blocking: {", ".join(existing)}')
    if not new:
        print(f'{len(strings)} English strings use sentence case')
        return 0
    print('Use sentence case for these English strings (see docs/android-ui-patterns.md), '
          f'or allow-list a proper noun or key in {SENTENCE_TEST}:')
    for name, (text, words) in sorted(new.items())[:LISTED]:
        print(f'  {name}: "{text}" ({", ".join(words)})')
    if len(new) > LISTED:
        print(f'  ... and {len(new) - LISTED} more')
    return 1


if __name__ == '__main__':
    sys.exit(main())
