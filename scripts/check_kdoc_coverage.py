"""Require KDoc or docstrings on most functions a change touches.

A function counts as touched when the change adds or edits a line between its first
line (annotations, decorators and modifiers included) and its last line, or deletes
lines from inside it. Kotlin functions need a `/** ... */` block above them (or
between their annotations and `fun`), Python functions a docstring. Kotlin
declarations come from the tokenizer in check_oversized_growth.py, so text in
string literals and comments is never read as a function. The check passes when at
least 80% of the touched functions in `.kt` and `.py` files are documented.
Generated and build outputs are skipped. Files are read from the git objects of
--head, so the working tree does not matter.

Exit codes: 0 pass (or nothing to check), 1 below the gate, 2 the check could not run.
"""
import argparse
import ast
import re
import subprocess
import sys

try:
    from scripts.check_oversized_growth import CONTINUES, OPEN_ENDS, _matching, function_body, function_header, tokenize
except ImportError:
    from check_oversized_growth import CONTINUES, OPEN_ENDS, _matching, function_body, function_header, tokenize

GATE = 0.8
LISTED = 20

MODIFIERS = {
    'public', 'private', 'internal', 'protected', 'override', 'open', 'abstract', 'final', 'suspend',
    'inline', 'operator', 'infix', 'tailrec', 'external', 'actual', 'expect',
}
# Keywords that take a `@label` suffix, as in `this@Outer` or `return@forEach`.
LABELLED = {'break', 'continue', 'return', 'super', 'this'}
HUNK = re.compile(r'@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@')


def git(*args):
    """Run git and return its decoded standard output."""
    return subprocess.check_output(['git', '-c', 'core.quotePath=false', *args],
                                   stderr=subprocess.PIPE).decode('utf-8', 'replace')


def touched_lines(base, head):
    """Map each changed head path to (edited lines, deletion points), following renames.

    Lines are 1-based. A deletion point `n` means lines were removed between head lines
    `n` and `n + 1`; it maps to the indentation of the first removed non-blank line, or
    None. The first line decides which side of a Python boundary the deletion starts on. File headers are read only between `diff --git` and the first hunk.
    """
    diff = git('diff', '-U0', '-M', '--no-color', '--no-ext-diff', base, head)
    changes, current, in_header, point = {}, None, False, None
    for row in diff.split('\n'):
        if row.startswith('diff --git '):
            current, in_header, point = None, True, None
            continue
        if in_header and row.startswith('+++ '):
            # git ends the path with a tab when it contains a space.
            path = row[4:].removesuffix('\t')
            current = path[2:] if path.startswith('b/') else None
            if current:
                changes.setdefault(current, (set(), {}))
            continue
        match = HUNK.match(row)
        if not match:
            if current and point is not None and row.startswith('-') and row[1:].strip():
                deleted = changes[current][1]
                indent = len(row[1:]) - len(row[1:].lstrip())
                if deleted[point] is None:
                    deleted[point] = indent
            continue
        in_header, point = False, None
        if current:
            start = int(match.group(1))
            count = int(match.group(2) if match.group(2) is not None else 1)
            edited, deleted = changes[current]
            if count:
                edited.update(range(start, start + count))
            else:
                point = start
                deleted[point] = None
    return changes


def checked_path(path):
    """True for Kotlin and Python sources outside generated and build outputs."""
    return path.endswith(('.kt', '.py')) and '/generated/' not in path and '/build/' not in path


def _is_name(token):
    """True for an identifier or backticked name token."""
    return token.text[:1].isalnum() or token.text[:1] in '_`'


def _matching_back(tokens, close_index, open_, close):
    """Index of the bracket that opens the one at `close_index`, or -1."""
    depth = 0
    for k in range(close_index, -1, -1):
        if tokens[k].text == close:
            depth += 1
        elif tokens[k].text == open_:
            depth -= 1
            if not depth:
                return k
    return -1


def _annotation_start(tokens, last):
    """Index of the `@` of an annotation that ends at token `last`, or None.

    An `@` right after `this`, `super`, `return`, `break` or `continue` starts a label
    reference such as `this@Outer.call()`, not an annotation.
    """
    k = last
    if tokens[k].text in ')]':
        k = _matching_back(tokens, k, '(' if tokens[k].text == ')' else '[', tokens[k].text)
        if k > 0 and tokens[k].text == '[' and tokens[k - 1].text == '@':
            return k - 1  # `@[First Second]`
        k -= 1
    if k < 0 or not _is_name(tokens[k]):
        return None
    while k >= 2 and tokens[k - 1].text == '.' and _is_name(tokens[k - 2]):
        k -= 2
    if k >= 1 and tokens[k - 1].text == '@':
        if k >= 2 and tokens[k - 2].text in LABELLED and tokens[k - 2].last_line == tokens[k - 1].line:
            return None
        return k - 1
    if k >= 3 and tokens[k - 1].text == ':' and _is_name(tokens[k - 2]) and tokens[k - 3].text == '@':
        return k - 3  # a use-site target such as `@get:JvmName("x")`
    return None


def _declaration_start(tokens, fun_index):
    """Index of the first annotation or modifier attached to the `fun` at `fun_index`."""
    start, k = fun_index, fun_index - 1
    while k >= 0:
        if tokens[k].text in MODIFIERS:
            start = k
        else:
            annotation = _annotation_start(tokens, k)
            if annotation is None:
                break
            start = annotation
        k = start - 1
    return start


def _header_end(tokens, params_end):
    """Index of the last token of a function declared without a body."""
    depth, k = 0, params_end
    while k + 1 < len(tokens):
        current, following = tokens[k], tokens[k + 1]
        if not depth and following.text in (')', ']', '}', ';'):
            break
        if (not depth and following.line > current.last_line
                and current.text not in OPEN_ENDS and following.text not in CONTINUES):
            break
        depth += {'(': 1, '[': 1, ')': -1, ']': -1}.get(following.text, 0)
        k += 1
    return k


def _documented(lines, code_lines, first, last):
    """True when a `/** ... */` block sits on lines `first` to `last` outside code."""
    for number in range(first, last + 1):
        text = lines[number - 1]
        if text.lstrip().startswith('//'):
            continue
        if text.lstrip().startswith('/**') or (number not in code_lines and re.search(r'/\*\*(?!/)', text)):
            return True
    return False


def kotlin_functions(text):
    """Return (name, first line, last line, documented) for each named Kotlin function, using 1-based lines.

    The first line is the first attached annotation or modifier. KDoc counts when it
    sits between the previous code and the `fun` keyword.
    """
    tokens = tokenize(text)
    lines = text.split('\n')
    code_lines = {line for token in tokens for line in range(token.line, token.last_line + 1)}
    found = []
    for k, token in enumerate(tokens):
        if token.text != 'fun':
            continue
        if k + 1 < len(tokens) and tokens[k + 1].text == '(':
            close = _matching(tokens, k + 1, '(', ')')
            if close + 1 >= len(tokens) or tokens[close + 1].text != '.':
                continue  # an anonymous function, not a function-type receiver
        names, params = function_header(tokens, k)
        if not names or params >= len(tokens):
            continue
        params_end = _matching(tokens, params, '(', ')')
        body = function_body(tokens, params_end)
        last = body[1] if body else _header_end(tokens, params_end)
        start = _declaration_start(tokens, k)
        previous_line = tokens[start - 1].last_line if start else 0
        documented = _documented(lines, code_lines, previous_line + 1, token.line)
        found.append((names[-1].strip('`'), tokens[start].line, tokens[last].last_line, documented))
    return found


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
    for path, (edited, deleted) in sorted(touched_lines(base, head).items()):
        if not checked_path(path) or not (edited or deleted):
            continue
        try:
            text = git('show', f'{head}:{path}')
        except subprocess.CalledProcessError:
            continue
        functions = kotlin_functions(text) if path.endswith('.kt') else python_functions(text)
        if functions is None:
            unparsed.append(path)
            continue
        lines = text.split('\n')
        for name, first, last, documented in functions:
            # A Python body has no closing line, so lines removed from its end sit at `last`.
            # They belong to it only when they were indented deeper than its `def`.
            def_indent = len(lines[first - 1]) - len(lines[first - 1].lstrip())
            if (any(first <= line <= last for line in edited)
                    or any(first <= point < last for point in deleted)
                    or any(point == last and indent is not None and indent > def_indent
                           for point, indent in deleted.items() if path.endswith('.py'))):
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
