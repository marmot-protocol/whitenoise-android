"""Select required validation and supplemental campaigns from the complete Git diff."""

import argparse
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess


# Kotlin test inputs never qualify as docs-only. Their validating consumers
# run in full integration; selected metadata may use the PR precheck.
BUILD_INPUT_DOCS = {
    'docs/composer-dictation-device-matrix.md',
    'docs/invariant-gates.md',
}

# Validated metadata changes affect tests but do not alter build/tool execution.
# They must never qualify as docs-only; their validators remain unconditional.
TEST_METADATA = {
    'config/maestro-screen-assertions.json',
    'docs/invariant-gates.md',
    'docs/manual-release-testing-surfaces.json',
}
INVARIANT_GATE_RECORD = re.compile(r'docs/invariant-gates/[A-Za-z0-9_]+\.md')


def test_metadata_path(path):
    """Recognize metadata that needs test validation in the PR precheck."""
    return (path in TEST_METADATA or
            INVARIANT_GATE_RECORD.fullmatch(path) is not None or
            (path.startswith('docs/manual-release-testing/surfaces/') and path.endswith('.json')))


ROOT_DOCS = {'README.md', 'AGENTS.md', 'CLAUDE.md', 'CONTRIBUTING.md',
             'SECURITY.md', 'CODE_OF_CONDUCT.md', 'CHANGELOG.md'}

# Only `:app:detekt` reads the baseline, and every PR lane and the queue already run it.
# Treating it as ordinary keeps the many PRs that merely refresh it out of the full lane.
DETEKT_BASELINE = 'config/detekt/detekt-baseline.xml'
REPO_ROOT = Path(__file__).resolve().parents[1]
SCREENSHOT_REGISTRY = REPO_ROOT / 'config/screenshot-baseline-owners.txt'
KOTLIN_IGNORED_TOKEN = re.compile(
    r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
)
KOTLIN_TOP_LEVEL_DECL = re.compile(
    r'\b(?:(private|internal|public|protected)\s+)?'
    r'(?:(?:open|abstract|sealed|data|enum|value|inline|const|suspend|override|'
    r'actual|expect|external|tailrec|operator|infix|final|annotation|lateinit)\s+)*'
    r'(class|interface|object|fun|val|var|typealias)\b(?:\s+([A-Za-z_]\w*))?'
)
JVM_TEST_FLAVORS = {'test': ('Zapstore', 'Play'), 'testZapstore': ('Zapstore',), 'testPlay': ('Play',)}
JVM_PACKAGE = re.compile(r'^package ([a-zA-Z_]\w*(?:\.[a-zA-Z_]\w*)*)\s*;?$', re.MULTILINE | re.ASCII)
JVM_DECLARATION = re.compile(
    r'^(?:@[^\r\n]*?[ \t]+)*(?P<modifiers>(?:[a-zA-Z_]+[ \t]+)*?)'
    r'(?:(?P<class>class)[ \t]+(?P<name>[a-zA-Z_]\w*)\b'
    r'|(?:class|fun|val|var|object|interface|typealias|enum|record|@interface)\b)',
    re.MULTILINE | re.ASCII,
)
JVM_TEST = re.compile(r'^\s*@(?:org\.junit\.)?Test\b', re.MULTILINE)
JVM_NON_CODE = re.compile(r'//[^\r\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|'
                          r'"(?:\\.|[^"\\\r\n])*"|\'(?:\\.|[^\'\\\r\n])*\'')


def documentation_path(path):
    """Classify plain documentation separately from validated build inputs."""
    if path in BUILD_INPUT_DOCS or path.startswith('docs/invariant-gates/'):
        return False
    parts = PurePosixPath(path).parts
    if not parts or path.startswith('/') or any(p in {'.', '..'} for p in parts):
        return False
    if any(ord(c) < 32 for c in path) or '\\' in path:
        return False
    return path in ROOT_DOCS or (parts[0] == 'docs' and path.endswith('.md'))


def docs_only_diff(raw):
    """Raw --no-renames output includes deleted paths and both file modes."""
    fields = raw.split(b'\0')
    if not raw or fields[-1] != b'' or len(fields) % 2 != 1:
        return False
    for index in range(0, len(fields) - 1, 2):
        try:
            metadata = fields[index].decode('ascii').split()
            path = fields[index + 1].decode('utf-8')
        except UnicodeDecodeError:
            return False
        if len(metadata) != 5 or not metadata[0].startswith(':'):
            return False
        old_mode, new_mode = metadata[0][1:], metadata[1]
        if metadata[4] not in {'A', 'M', 'D'}:
            return False
        if (old_mode not in {'000000', '100644'} or
                new_mode not in {'000000', '100644'}):
            return False  # Executable files, symlinks and submodules run full CI.
        if not documentation_path(path):
            return False
    return True


def checked_out_pr_merge(expected_head):
    """Return the checked-out merge's base and commit after verifying its PR head."""
    if not re.fullmatch(r'[0-9a-f]{40}', expected_head):
        return '', ''
    try:
        completed = subprocess.run(['git', 'rev-list', '--parents', '-n', '1', 'HEAD'],
                                   capture_output=True, text=True, check=True, timeout=30)
    except (OSError, subprocess.SubprocessError):
        return '', ''
    commits = completed.stdout.split()
    if len(commits) == 3 and commits[2] == expected_head:
        return commits[1], commits[0]
    return '', ''


def complete_diff(event, base, head):
    """Compare the selected checkout with its base, including queued integrations."""
    if event not in {'pull_request', 'push', 'merge_group'}:
        return None
    if not all(re.fullmatch(r'[0-9a-f]{40}', ref or '') for ref in (base, head)):
        return None
    try:
        if event == 'merge_group':
            # A queue base must be contained in its integration commit. Missing
            # objects or a raced/invalid event select conservative validation.
            subprocess.run(['git', 'merge-base', '--is-ancestor', base, head],
                           capture_output=True, check=True, timeout=30)
        diff = subprocess.run(
            ['git', 'diff', '--raw', '--no-abbrev', '--no-renames', '-z',
             f'{base}{".." if event == "merge_group" else "..."}{head}'],
            capture_output=True, check=True, timeout=30,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    return diff.stdout


def supplemental_campaigns_diff(raw):
    """Only known ordinary source/prose changes defer report/reproduction campaigns.

    These are nightly diagnostics, not compilation/security/regression gates.
    Build/packaging/toolchain/CI inputs and every unknown diff run the campaigns.
    """
    fields = raw.split(b'\0')
    if not raw or fields[-1] != b'' or len(fields) % 2 != 1:
        return True
    for index in range(0, len(fields) - 1, 2):
        try:
            metadata = fields[index].decode('ascii').split()
            path = fields[index + 1].decode('utf-8')
        except UnicodeDecodeError:
            return True
        if len(metadata) != 5 or not metadata[0].startswith(':'):
            return True
        old, new, before, after, status = metadata[0][1:], *metadata[1:]
        expected_modes = {'A': ('000000', '100644'), 'M': ('100644', '100644'),
                          'D': ('100644', '000000')}
        if ((old, new) != expected_modes.get(status)
                or not all(re.fullmatch(r'[0-9a-f]{40}', h) for h in (before, after))):
            return True
        parts = PurePosixPath(path).parts
        if (not parts or str(PurePosixPath(path)) != path or path.startswith('/') or '..' in parts or '.' in parts
                or '\\' in path or any(ord(c) < 32 for c in path)):
            return True
        ordinary = documentation_path(path) or test_metadata_path(path) or path == DETEKT_BASELINE
        if path.startswith('app/src/'):
            # Any res/xml file can define manifest-linked policy in any source set.
            if len(parts) == 6 and parts[3] == 'res' and parts[4].split('-', 1)[0] == 'xml':
                return True
            ordinary |= (len(parts) > 4 and parts[3] == 'java' and
                         path.endswith(('.kt', '.java')))
            ordinary |= (path.startswith('app/src/main/res/') and
                         path.endswith(('.xml', '.png', '.webp', '.jpg', '.jpeg')))
            ordinary |= path.startswith('app/src/test/snapshots/') and path.endswith('.png')
        if not ordinary:
            return True
    return False


def tooling_regressions_diff(raw):
    """Only defer isolated host suites for known ordinary production changes.

    Scripts/tools/fixtures/build inputs fall through the conservative classifier.
    Android test fixtures also feed host suites. Source-reading Maestro contract
    suites are intentionally unconditional in the workflow.
    """
    if raw is None or supplemental_campaigns_diff(raw):
        return True
    fields = raw.split(b'\0')
    return any(fields[index].startswith(b'app/src/androidTest')
               for index in range(1, len(fields) - 1, 2))


def test_file_declares_shared_helper(rel_path):
    """Return True unless a checked-out Kotlin test file declares only its own test class and private helpers."""
    path = REPO_ROOT / rel_path
    if path.suffix != '.kt':
        return True
    try:
        text = path.read_text(encoding='utf-8')
    except (OSError, UnicodeError):
        return True
    stripped = KOTLIN_IGNORED_TOKEN.sub(
        lambda match: '\n' * match.group().count('\n') if match.group().startswith(('//', '/*')) else '""',
        text,
    )
    if re.search(r'(?<!private\s)\bcompanion\s+object\b', stripped):
        return True
    top_chars = []
    braces = parens = 0
    for char in stripped:
        if char == '{':
            braces += 1
        elif char == '}':
            braces -= 1
            if braces < 0:
                return True
        elif char == '(':
            parens += 1
        elif char == ')':
            parens -= 1
            if parens < 0:
                return True
        elif braces == 0 and parens == 0:
            top_chars.append(char)
    if braces != 0 or parens != 0:
        return True
    stem = path.stem
    for match in KOTLIN_TOP_LEVEL_DECL.finditer(''.join(top_chars)):
        visibility, kind, ident = match.group(1), match.group(2), match.group(3)
        if visibility == 'private':
            continue
        if kind == 'class' and ident == stem and not re.search(r'\b(?:open|abstract|sealed)\b', match.group(0)):
            continue
        return True
    return False


def jvm_test_classes(text, is_java):
    """Find selectable test classes in a file with no exported top-level helpers."""
    if any(token.startswith('/*') and '/*' in token[2:-2] for token in JVM_NON_CODE.findall(text)):
        return None  # Nested comments need a full Kotlin parser.
    text = JVM_NON_CODE.sub(lambda match: re.sub(r'[^\r\n]', ' ', match[0]), text)
    package = JVM_PACKAGE.search(text)
    declarations = list(JVM_DECLARATION.finditer(text))
    tests = set()
    for index, declaration in enumerate(declarations):
        modifiers = set(declaration['modifiers'].split())
        if 'private' in modifiers:
            continue  # File-private Kotlin helpers are exercised by the tests in this file.
        end = declarations[index + 1].start() if index + 1 < len(declarations) else len(text)
        if (not declaration['class'] or modifiers & {'open', 'abstract', 'sealed'}
                or (is_java and 'final' not in modifiers)
                or not JVM_TEST.search(text, declaration.end(), end)):
            return None
        tests.add(declaration['name'])
    return {f'{package[1]}.{test}' for test in tests} if package and tests else None


def has_test_class_consumers(root, classes, paths):
    """Detect references from source files that will not be selected by the class filters."""
    names = {name.rsplit('.', 1)[-1] for name in classes}
    try:
        search = subprocess.run(
            ['git', 'grep', '-Ilz', '-w', '-F', '-f', '-', '--',
             ':(glob)app/src/**/*.kt', ':(glob)app/src/**/*.java'],
            input='\n'.join(sorted(names)).encode(), cwd=root, capture_output=True, timeout=30,
        )
        matches = set(search.stdout.decode('utf-8').split('\0')[:-1])
    except (OSError, UnicodeError, subprocess.SubprocessError):
        return True
    return search.returncode not in {0, 1} or bool(matches - paths)


def changed_jvm_tests(raw, root=Path('.')):
    """Map known changed test sources to variant-specific Gradle filters, or require full CI."""
    selected = {'Zapstore': set(), 'Play': set()}
    paths = set()
    fields = raw.split(b'\0')
    for metadata, source in zip(fields[::2], fields[1::2]):
        path = source.decode('utf-8')
        parts = path.split('/')
        if parts[:2] != ['app', 'src'] or len(parts) < 5 or not parts[2].startswith('test'):
            continue
        if parts[3] == 'snapshots' and parts[-1].endswith('.png'):
            continue
        flavors = JVM_TEST_FLAVORS.get(parts[2])
        if (not flavors or parts[3] not in {'java', 'kotlin'}
                or not parts[-1].endswith(('.kt', '.java')) or metadata.endswith(b' D')):
            return None
        try:
            text = root.joinpath(*parts).read_text(encoding='utf-8')
            is_java = path.endswith('.java')
            classes = jvm_test_classes(text, is_java)
            if not classes:
                return None
            old = metadata.split()[2].decode('ascii')
            if old != '0' * 40:
                before = subprocess.check_output(['git', 'cat-file', 'blob', old], cwd=root,
                                                 stderr=subprocess.PIPE, timeout=30).decode('utf-8')
                if jvm_test_classes(before, is_java) != classes:
                    return None  # A removed or renamed declaration can change an unchanged caller.
        except (OSError, UnicodeError, subprocess.SubprocessError):
            return None
        paths.add(path)
        for flavor in flavors:
            selected[flavor].update(classes)
    if paths and has_test_class_consumers(root, selected['Zapstore'] | selected['Play'], paths):
        return None
    return selected


def screenshot_inputs_diff(raw):
    """Select hosted screenshots for known rendering and golden paths in a validated diff."""
    touched_tests = set()
    for encoded in raw.split(b'\0')[1::2]:
        parts = encoded.split(b'/')
        if len(parts) < 5 or parts[:2] != [b'app', b'src']:
            continue
        name = parts[-1]
        is_jvm_test = parts[2].startswith(b'test')
        if is_jvm_test and name.endswith((b'.kt', b'.java')):
            touched_tests.add(name.rsplit(b'.', 1)[0].decode('utf-8'))
        is_private_leaf_test = (
            is_jvm_test
            and name.endswith((b'Test.kt', b'Test.java'))
            and not test_file_declares_shared_helper(encoded.decode('utf-8'))
        )
        if (parts[3] in {b'res', b'snapshots'}
                or b'screenshot' in encoded.lower()
                or (not is_private_leaf_test
                    and any(part in {b'ui', b'widget', b'translation', b'share', b'notifications'}
                            for part in parts[4:-1]))
                or name.startswith(b'MainActivity')
                or name in {b'TtsTrustWarning.kt', b'AppStateTtsDestination.kt', b'AppLockBackgroundSecureFlag.kt'}
                or name.endswith((b'Activity.kt', b'Activity.java', b'ScreenshotTest.kt', b'ScreenshotTest.java'))):
            return True
    if not touched_tests:
        return False
    try:
        lines = SCREENSHOT_REGISTRY.read_text(encoding='utf-8').splitlines()
    except (OSError, UnicodeError):
        return True
    for raw_filter in lines:
        owner = raw_filter.strip()
        if not owner or owner.startswith(('#', 'diagnostic:')):
            continue
        if match := re.fullmatch(r'\*\.([A-Z]\w*)(?:\.\w+)?', owner):
            if match[1] in touched_tests:
                return True
        elif match := re.fullmatch(r'\*([A-Z]\w*)', owner):
            if any(name.endswith(match[1]) for name in touched_tests):
                return True
        else:
            return True
    return False


def validation_selection(event, configured_mode, labels, raw):
    """Derive mutually exclusive modes from one complete-diff observation."""
    precheck_enabled = configured_mode in {'develop-post-merge', 'merge-queue'}
    labels_valid = isinstance(labels, list) and all(isinstance(label, str) for label in labels)
    has_full_label = labels_valid and 'ci:full' in labels
    tooling_risk = tooling_regressions_diff(raw)
    risky = raw is None or supplemental_campaigns_diff(raw) or (
        configured_mode == 'develop-post-merge' and tooling_risk)
    if configured_mode == 'develop-post-merge' and not risky and changed_jvm_tests(raw) is None:
        risky = True
    if (event != 'pull_request' or has_full_label or configured_mode == 'full'
            or (precheck_enabled and (not labels_valid or risky))):
        mode = 'full'
    elif configured_mode == 'develop-post-merge' and not screenshot_inputs_diff(raw):
        mode = 'compile-pr'
    else:
        mode = 'precheck' if precheck_enabled else 'legacy-pr'
    full = mode == 'full'
    docs = event == 'pull_request' and raw is not None and docs_only_diff(raw) and not full
    return {'ci_mode': mode, 'precheck': str(mode == 'precheck').lower(),
            'full_matrix': str(full).lower(), 'docs_only': str(docs).lower(),
            'supplemental_campaigns': str(risky).lower(),
            'tooling_regressions': str(full or not labels_valid or tooling_risk).lower()}


def configured_pr_mode(base_branch, setting, develop_setting):
    """Select the branch policy using exact, case-sensitive names."""
    if base_branch == 'develop':
        return 'develop-post-merge' if develop_setting in {'', 'compile'} else 'full'
    return 'merge-queue' if base_branch == 'master' and setting == 'merge-queue' else ''


def main():
    """Classify the tested checkout and emit the validation lane and verified PR bases."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--event', required=True)
    parser.add_argument('--base', default='')
    parser.add_argument('--head', required=True)
    args = parser.parse_args()
    try:
        labels = json.loads(os.environ.get('CI_CURRENT_LABELS', 'null'))
    except (ValueError, TypeError):
        labels = None
    base, head = args.base, args.head
    if args.event == 'pull_request':
        base, head = checked_out_pr_merge(head)
    raw = complete_diff(args.event, base, head)
    mode = configured_pr_mode(os.environ.get('CI_BASE_REF', ''), os.environ.get('ANDROID_CI_MODE', ''),
                              os.environ.get('ANDROID_DEVELOP_CI_MODE', ''))
    selection = validation_selection(args.event, mode, labels, raw)
    selection['pr_base'] = base if args.event == 'pull_request' else ''
    selection['proof_base'] = selection['pr_base'] if raw is not None else ''
    line = ''.join(f'{key}={value}\n' for key, value in selection.items())
    print(line, end='')
    if output := os.environ.get('GITHUB_OUTPUT'):
        with open(output, 'a', encoding='utf-8') as stream:
            stream.write(line)


if __name__ == '__main__':
    main()
