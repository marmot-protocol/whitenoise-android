"""Require KDoc or docstrings on most functions a change touches.

A function counts as touched when the change adds or edits a line between its first
line (annotations and decorators included) and its last line; a pure deletion
touches the line after it. Kotlin functions need a `/** ... */` block above them,
Python functions a docstring. The check passes when at least 80% of the touched
functions in `.kt` and `.py` files are documented. Generated and build outputs are
skipped. Files are read from the git objects of --head, so the working tree does
not matter.

Exit codes: 0 pass (or nothing to check), 1 below the gate, 2 the check could not run.
"""
import argparse
import ast
import re
import subprocess
import sys

GATE = 0.8
LISTED = 20

KOTLIN_FUN = re.compile(
    r'^(\s*)(?:@[\w.]+(?:\([^)]*\))?\s+)*'
    r'(?:(?:public|private|internal|protected|override|open|abstract|final|suspend|inline|'
    r'operator|infix|tailrec|external|actual|expect)\s+)*'
    r'fun\s+(?!interface\b)(?:<[^>]*>\s*)?(?:[\w.]+(?:<[^>]*>)?\??\.)?(`[^`]+`|\w+)')
HUNK = re.compile(r'@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@')


def git(*args):
    """Run git and return its decoded standard output."""
    return subprocess.check_output(['git', '-c', 'core.quotePath=false', *args],
                                   stderr=subprocess.PIPE).decode('utf-8', 'replace')


def touched_lines(base, head):
    """Map each changed head path to its added or modified 1-based line numbers, following renames."""
    diff = git('diff', '-U0', '-M', '--no-color', '--no-ext-diff', base, head)
    lines, current = {}, None
    for row in diff.split('\n'):
        if row.startswith('+++ '):
            current = row[6:] if row.startswith('+++ b/') else None
            if current:
                lines.setdefault(current, set())
            continue
        match = HUNK.match(row)
        if match and current:
            start = int(match.group(1))
            count = int(match.group(2) if match.group(2) is not None else 1)
            lines[current].update(range(max(start, 1), start + max(count, 1)))
    return lines


def checked_path(path):
    """True for Kotlin and Python sources outside generated and build outputs."""
    return path.endswith(('.kt', '.py')) and '/generated/' not in path and '/build/' not in path


def kotlin_functions(text):
    """Return (name, first line, last line, documented) for each Kotlin `fun`, using 1-based lines."""
    lines = text.split('\n')
    found = []
    for index, line in enumerate(lines):
        match = KOTLIN_FUN.match(line)
        if not match:
            continue
        indent = len(match.group(1))
        end = index
        for later in range(index + 1, len(lines)):
            stripped = lines[later].strip()
            if not stripped:
                continue
            depth = len(lines[later]) - len(lines[later].lstrip())
            if depth > indent or (depth == indent and stripped[0] in ')]}'):
                end = later
                continue
            break
        found.append((match.group(2).strip('`'), index + 1, end + 1, has_kdoc(lines, index)))
    return found


def has_kdoc(lines, index):
    """True when a `/** ... */` block sits above line `index`, skipping annotations and line comments."""
    above = index - 1
    while above >= 0:
        stripped = lines[above].strip()
        if stripped.startswith(('@', '//')) or (stripped and stripped[0] in ')"' and not stripped.endswith('*/')):
            above -= 1
            continue
        if stripped.endswith('*/'):
            while above >= 0 and '/*' not in lines[above]:
                above -= 1
            return above >= 0 and '/**' in lines[above]
        return False
    return False


def python_functions(text):
    """Return (name, first line, last line, documented) for each Python function, or None if it does not parse."""
    try:
        tree = ast.parse(text)
    except SyntaxError:
        return None
    found = []
    for node in ast.walk(tree):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            first = min([node.lineno] + [decorator.lineno for decorator in node.decorator_list])
            found.append((node.name, first, node.end_lineno, ast.get_docstring(node) is not None))
    return found


def coverage(base, head):
    """Return (touched function count, undocumented 'path:line name' entries, unparsable paths)."""
    total, missing, unparsed = 0, [], []
    for path, touched in sorted(touched_lines(base, head).items()):
        if not checked_path(path) or not touched:
            continue
        try:
            text = git('show', f'{head}:{path}')
        except subprocess.CalledProcessError:
            continue
        functions = kotlin_functions(text) if path.endswith('.kt') else python_functions(text)
        if functions is None:
            unparsed.append(path)
            continue
        for name, first, last, documented in functions:
            if any(first <= line <= last for line in touched):
                total += 1
                if not documented:
                    missing.append(f'{path}:{first} {name}')
    return total, missing, unparsed


def report(total, missing, gate=GATE):
    """Return (passed, message) for the counted functions."""
    if not total:
        return True, 'No touched functions to check'
    covered = total - len(missing)
    passed = covered >= gate * total
    lines = [f'{covered}/{total} touched functions have KDoc or a docstring '
             f'({covered * 100 // total}%, gate {round(gate * 100)}%)']
    if not passed:
        lines.append('Document these functions (or enough of them to reach the gate):')
    lines += [f'  no KDoc: {entry}' for entry in missing[:LISTED]]
    if len(missing) > LISTED:
        lines.append(f'  ... and {len(missing) - LISTED} more')
    return passed, '\n'.join(lines)


def main(argv=None):
    """Check the touched functions between --base and --head."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--base', required=True, help='commit the change is compared against')
    parser.add_argument('--head', default='HEAD', help='commit to check (default HEAD)')
    args = parser.parse_args(argv)
    try:
        total, missing, unparsed = coverage(args.base, args.head)
    except subprocess.CalledProcessError as error:
        print(f'Could not read the diff: {error.stderr.decode(errors="replace").strip()}', file=sys.stderr)
        return 2
    if unparsed:
        print('Could not parse ' + ', '.join(unparsed), file=sys.stderr)
        return 2
    passed, message = report(total, missing)
    print(message)
    return 0 if passed else 1


if __name__ == '__main__':
    sys.exit(main())
