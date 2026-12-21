"""Fail when a change makes an oversized Kotlin file or function larger.

The size ratchet and the detekt baseline let existing oversized files and
functions stay as they are. This check stops them from growing: compared with
the base revision, a file over FILE_BUDGET lines and a function over
FUNCTION_BUDGET code lines may stay the same size or shrink, never grow. New
code for such an owner goes in a topic file. See docs/code-structure.md.

A function's size is the code lines of its body, as in detekt's LongMethod; local
functions count toward the function that contains them. A function is compared with
the base function of the same enclosing type, receiver and name, preferring the same
parameter types and then the same file (or its renamed version) over a function that
left another changed file, so moves and members moved to extensions on the same type
are still checked. Among several candidates, such as overloads, the largest is used.
A renamed function counts as new.

With --develop, a change that brings develop commits the base does not have (a release
PR into master) is compared with its merge-base with develop instead, so only code that
is new relative to develop counts; develop PRs already enforce the rest. A change
branched from the base itself, such as a master hotfix, keeps the given base.
"""
import argparse
from dataclasses import dataclass
from pathlib import Path
import subprocess
import sys

try:
    from scripts.check_source_size_baseline import BASELINE, parse as parse_baseline
except ImportError:
    from check_source_size_baseline import BASELINE, parse as parse_baseline

SOURCE_ROOT = 'app/src/main/java/'
FILE_BUDGET = 600
FUNCTION_BUDGET = 60

DECLARATION_STARTS = {
    'fun', 'val', 'var', 'class', 'object', 'interface', 'override', 'private', 'internal',
    'public', 'protected', 'init', 'companion', 'enum', 'data', 'sealed', 'abstract', 'open',
    'const', 'lateinit', 'typealias', 'inline', 'operator', 'infix', 'tailrec',
    'import', 'package', '@',
}
# A newline does not end an expression body before these tokens or after OPEN_ENDS.
CONTINUES = {
    '.', '?.', '?:', '&&', '||', '+', '-', '*', '/', '%', '->', 'as', 'as?', 'is', 'in', '!in',
    'else', 'catch', 'finally', '==', '!=', '===', '!==', '<', '>', '<=', '>=', '..', '..<', ':',
    '=', ')', ']', '}', ',',
}
# `<` and `>` also close type arguments (`as List<String>`), so they do not hold a body open.
OPEN_ENDS = CONTINUES - {')', ']', '}', '<', '>'} | {'(', '[', '{', '!', 'return', 'throw'}
# Keywords that are never the name of an infix call. The OPERANDS among them still end an operand.
KEYWORDS = {
    'as', 'break', 'by', 'catch', 'class', 'continue', 'do', 'else', 'false', 'finally', 'for', 'fun',
    'if', 'in', 'interface', 'is', 'null', 'object', 'package', 'return', 'super', 'this', 'throw', 'true',
    'try', 'typealias', 'typeof', 'val', 'var', 'when', 'where', 'while',
}
OPERANDS = {'false', 'null', 'super', 'this', 'true'}
PUNCTUATION = sorted(
    ['?.', '?:', '&&', '||', '->', '::', '..<', '..', '==', '!=', '===', '!==', '<=', '>=', '+=', '!!',
     '-=', '*=', '/=', '%=', '++', '--', 'as?', '!in'],
    key=len,
    reverse=True,
)


@dataclass(frozen=True)
class Token:
    text: str
    line: int
    last_line: int


def tokenize(source: str) -> list[Token]:
    """Code tokens of a Kotlin source; comments are dropped and each string literal is one token."""
    tokens: list[Token] = []
    i, line, n = 0, 1, len(source)

    def skip_string(start: int) -> int:
        """Index just past the string literal that starts at `start`, templates included."""
        raw = source.startswith('"""', start)
        # A `$$"""` string interpolates only at `$${`; a single `$` is literal there.
        dollars = 0
        while start - dollars - 1 >= 0 and source[start - dollars - 1] == '$':
            dollars += 1
        dollars = max(1, dollars)
        j = start + (3 if raw else 1)
        while j < n:
            if raw and source.startswith('"""', j):
                j += 3
                while j < n and source[j] == '"':
                    j += 1
                return j
            c = source[j]
            if not raw and c == '\\':
                j += 2
                continue
            if not raw and c == '"':
                return j + 1
            if source.startswith('$' * dollars + '{', j):
                j = skip_template(j + dollars + 1)
                continue
            j += 1
        return n

    def skip_template(j: int) -> int:
        depth = 1
        while j < n and depth:
            c = source[j]
            if c == '"':
                j = skip_string(j)
                continue
            if c == "'":
                j = skip_char(j)
                continue
            if source.startswith('//', j):
                end = source.find('\n', j)
                j = n if end < 0 else end
                continue
            if source.startswith('/*', j):
                j = skip_block_comment(j)
                continue
            depth += {'{': 1, '}': -1}.get(c, 0)
            j += 1
        return j

    def skip_char(j: int) -> int:
        k = j + 1
        while k < n and source[k] != "'":
            k += 2 if source[k] == '\\' else 1
        return k + 1

    def skip_block_comment(j: int) -> int:
        depth, k = 0, j
        while k < n:
            if source.startswith('/*', k):
                depth += 1
                k += 2
            elif source.startswith('*/', k):
                depth -= 1
                k += 2
                if not depth:
                    return k
            else:
                k += 1
        return n

    while i < n:
        c = source[i]
        if c == '\n':
            line += 1
            i += 1
        elif c.isspace():
            i += 1
        elif source.startswith('//', i):
            end = source.find('\n', i)
            i = n if end < 0 else end
        elif source.startswith('/*', i):
            end = skip_block_comment(i)
            line += source.count('\n', i, end)
            i = end
        elif c == '"' or c == "'":
            end = skip_string(i) if c == '"' else skip_char(i)
            last = line + source.count('\n', i, end)
            tokens.append(Token(source[i:end], line, last))
            line, i = last, end
        elif c == '`':
            end = source.find('`', i + 1) + 1 or n
            tokens.append(Token(source[i:end], line, line))
            i = end
        elif c.isalnum() or c == '_':
            j = i
            while j < n and (source[j].isalnum() or source[j] in '_'):
                j += 1
            tokens.append(Token(source[i:j], line, line))
            i = j
        else:
            text = next((p for p in PUNCTUATION if source.startswith(p, i)), c)
            tokens.append(Token(text, line, line))
            i += len(text)
    return tokens


def _matching(tokens: list[Token], start: int, open_: str, close: str) -> int:
    depth = 0
    for k in range(start, len(tokens)):
        if tokens[k].text == open_:
            depth += 1
        elif tokens[k].text == close:
            depth -= 1
            if not depth:
                return k
    return len(tokens) - 1


def _infix_call(tokens: list[Token], k: int) -> bool:
    """True when the name at `k` calls an infix function, such as `to` in `a to b`.

    Names on one line alternate between operand and infix call (`a shl b to c`), so the
    run of plain names that ends at `k` is counted from the token before it: after an
    operand such as `)`, a literal or `this` the run starts with a call, otherwise with
    an operand. Kotlin allows a newline after an infix call, not before it.
    """
    def plain(token: Token) -> bool:
        """True for a name that can be an operand or an infix call."""
        return (token.text[:1].isalpha() or token.text[:1] in '_`') and token.text not in KEYWORDS

    def ends_operand(i: int) -> bool:
        """True when token `i` ends an operand on the line of the token after it."""
        if i < 0 or tokens[i].last_line != tokens[i + 1].line:
            return False
        text = tokens[i].text
        if text in ('++', '--'):
            # Postfix right after an operand (`x++ to y`); a prefix (`(++x)`, `0 to ++x`) starts one instead.
            same_line = i > 0 and tokens[i - 1].last_line == tokens[i].line
            operand = plain(tokens[i - 1]) and not _infix_call(tokens, i - 1)
            return same_line and (operand or ends_operand(i - 1))
        return (text in (')', ']', '}', '!!') or text in OPERANDS
                or text[0] in '"\'' or text[0].isdigit())

    if not plain(tokens[k]):
        return False
    first = k
    while first and tokens[first - 1].last_line == tokens[first].line and plain(tokens[first - 1]):
        first -= 1
    return ends_operand(first - 1) == ((k - first) % 2 == 0)


def _expression_end(tokens: list[Token], start: int) -> int:
    """Index of the last token of the expression body that begins after `start` (the `=`)."""
    depth, k = 0, start + 1
    while k < len(tokens):
        text = tokens[k].text
        if text in '([{':
            depth += 1
        elif text in ')]}':
            if not depth:
                return k - 1
            depth -= 1
        nxt = tokens[k + 1] if k + 1 < len(tokens) else None
        if (
            not depth
            and nxt is not None
            and nxt.line > tokens[k].last_line
            and text not in OPEN_ENDS
            and nxt.text not in CONTINUES
            and not _infix_call(tokens, k)
        ):
            return k
        k += 1
    return len(tokens) - 1


def _body(tokens: list[Token], after: int) -> tuple[int, int] | None:
    """(first, last) token indexes of the body of a declaration whose header ends before `after`."""
    depth, angle, k = 0, 0, after
    while k < len(tokens):
        text = tokens[k].text
        if text in '([':
            depth += 1
        elif text in ')]':
            depth -= 1
        elif not depth and text in '<>':
            angle += 1 if text == '<' else -1
        elif not depth and angle > 0 and text == '@':
            pass  # an annotated type argument such as `List<out @Marker T>`
        elif not depth and text == '{':
            return k, _matching(tokens, k, '{', '}')
        elif not depth and text == '=':
            return k, _expression_end(tokens, k)
        elif not depth and text == '@' and tokens[k - 1].text in (':', '->'):
            pass  # an annotated return type such as `: @Composable () -> Unit`
        elif not depth and (text in ('}', ';') or (text in DECLARATION_STARTS and k > after)):
            return None
        k += 1
    return None


def function_body(tokens: list[Token], params_end: int) -> tuple[int, int] | None:
    """(first, last) token indexes of the body of the function whose parameters close at `params_end`.

    None for a function without a body. A declaration right after the parameter list,
    such as the member after a bodyless interface method, does not lend it a body.
    """
    after = params_end + 1
    if after < len(tokens) and tokens[after].text in DECLARATION_STARTS:
        return None
    return _body(tokens, after)


def function_header(tokens: list[Token], k: int) -> tuple[list[str], int]:
    """Receiver and function names of the `fun` at `k`, and the index of its parameter `(`.

    The names are empty for an anonymous function or a `fun interface`.
    """
    if k + 1 >= len(tokens) or tokens[k + 1].text == 'interface':
        return [], k + 1
    j = k + 1
    if tokens[j].text == '<':
        j = _matching(tokens, j, '<', '>') + 1
    names: list[str] = []
    if j < len(tokens) and tokens[j].text == '(':
        # A function-type receiver such as `fun (() -> Unit).wrapped()`.
        end = _matching(tokens, j, '(', ')')
        names.append(''.join(token.text for token in tokens[j:end + 1]))
        j = end + 1
    angle = 0
    while j < len(tokens) and tokens[j].text != '(':
        text = tokens[j].text
        angle += {'<': 1, '>': -1}.get(text, 0)
        if not angle and (text[:1].isalnum() or text[:1] in '_`'):
            names.append(text)
        j += 1
    return names, j


@dataclass(frozen=True)
class Function:
    key: str
    line: int
    code_lines: int
    signature: tuple[str, ...] = ()


def _signature(tokens: list[Token], open_: int, close: int) -> tuple[str, ...]:
    """The parameter types between `open_` and `close`, so overloads can be told apart."""
    types: list[list[str]] = []
    depth, angle, part, vararg = 0, 0, None, False
    for token in tokens[open_ + 1:close]:
        text = token.text
        if not depth and not angle and text == ',':
            part, vararg = None, False
            continue
        if not depth and not angle and part is None and text == 'vararg':
            vararg = True
        if not depth and not angle and text == ':' and part is None:
            part = ['vararg '] if vararg else []
            types.append(part)
            continue
        if not depth and not angle and text == '=':
            part = None
        depth += {'(': 1, '[': 1, '{': 1, ')': -1, ']': -1, '}': -1}.get(text, 0)
        if part is not None:
            angle += {'<': 1, '>': -1}.get(text, 0)
            part.append(text)
    return tuple(''.join(part) for part in types)


def functions(source: str) -> list[Function]:
    """Every named function with a body, keyed by enclosing type, receiver and function names."""
    tokens = tokenize(source)
    # code_before[n] is the number of lines before line n that hold code.
    has_code = [False] * (source.count('\n') + 3)
    for token in tokens:
        for line in range(token.line, token.last_line + 1):
            has_code[line] = True
    code_before = [0]
    for flag in has_code:
        code_before.append(code_before[-1] + flag)
    scopes: list[tuple[str, int]] = []  # (name, last token index)
    found: list[Function] = []
    k = 0
    while k < len(tokens):
        while scopes and k > scopes[-1][1]:
            scopes.pop()
        text = tokens[k].text
        previous = tokens[k - 1].text if k else ''
        if text in ('class', 'object', 'interface') and previous != '::':
            name_index = k + 1
            name = tokens[name_index].text if name_index < len(tokens) else ''
            if not (name[:1].isalpha() or name[:1] in '_`'):
                name, name_index = ('Companion' if previous == 'companion' else '<anonymous>'), k
            body = _body(tokens, name_index + 1)
            if body and tokens[body[0]].text == '{':
                scopes.append((name, body[1]))
                k = body[0] + 1
                continue
        elif text == 'fun':
            names, j = function_header(tokens, k)
            name = names[-1] if names else None
            if name and j < len(tokens):
                params_end = _matching(tokens, j, '(', ')')
                body = function_body(tokens, params_end)
                if body:
                    first, last = body
                    # The body starts at `{`, or after `=` at the expression's first token.
                    start = tokens[first].line if tokens[first].text == '{' else tokens[min(first + 1, last)].line
                    lines = code_before[tokens[last].last_line + 1] - code_before[start]
                    # An extension `fun Owner.name()` gets the key of the member `Owner.name`, so a
                    # member moved to a topic file as an extension is still matched.
                    key = '.'.join([scope for scope, _ in scopes] + names)
                    found.append(Function(key, tokens[k].line, lines, _signature(tokens, j, params_end)))
                    scopes.append((name, last))
                    k = first + 1
                    continue
        k += 1
    return found


def line_count(text: str) -> int:
    """Lines as SourceFileSizeRatchetTest counts them: a trailing newline adds none."""
    return len(text.splitlines())


def _function_growth(path: str, function: Function, previous: Function | None) -> list[str]:
    if previous and previous.code_lines > FUNCTION_BUDGET and function.code_lines > previous.code_lines:
        return [
            f'::error file={path},line={function.line}::{function.key} is over {FUNCTION_BUDGET} code lines '
            f'and grew from {previous.code_lines} to {function.code_lines}. Extract the new part into its own '
            'function or composable, or move code out of this one first.'
        ]
    return []


def _baseline(
    old: list[tuple[int, Function, bool]],
    index: int,
    function: Function,
) -> Function | None:
    """The base function a head function in changed file `index` is compared with.

    `old` holds (file index, function, whether it left its file). Candidates share the head
    function's key. The first non-empty set wins: same file and parameter types, a function
    with those parameter types that left another file, same file, any function that left
    another file. Of several candidates the largest is used, so overloads, forwarding shims
    and moves never hide growth beyond the largest function of that name they could stand for.
    """
    same_key = [(i, f) for i, f, left in old if f.key == function.key and (i == index or left)]
    for keep in (
        lambda i, f: i == index and f.signature == function.signature,
        lambda i, f: f.signature == function.signature,
        lambda i, f: i == index,
        lambda i, f: True,
    ):
        candidates = [f for i, f in same_key if keep(i, f)]
        if candidates:
            return max(candidates, key=lambda f: f.code_lines)
    return None


def _baseline_key(path: str) -> str:
    """Path key as SourceFileSizeBaseline.kt records it (relative to app/src/main/java/)."""
    return path.removeprefix(SOURCE_ROOT)


def change_growth(
    files: list[tuple[str | None, str | None, str, str]],
    baseline: dict[str, int] | None = None,
) -> list[str]:
    """Problems across a change. Each entry is (base path, head path, base text, head text).

    A path is None when the file was added or deleted. A file present on both sides is
    compared with its base version; unbaselined or newly added files may not exceed
    FILE_BUDGET (600) lines, matching SourceFileSizeRatchetTest; functions are matched
    across every changed file.
    """
    problems: list[str] = []
    old: list[tuple[int, Function]] = []
    new: list[tuple[int, Function]] = []
    for index, (base_path, head_path, base, head) in enumerate(files):
        if head_path:
            after = line_count(head)
            key = _baseline_key(head_path)
            if base_path:
                before = line_count(base)
                if before > FILE_BUDGET and after > before:
                    problems.append(
                        f'::error file={head_path}::{head_path} is over {FILE_BUDGET} lines and grew from {before} '
                        f'to {after}. Put the new code in a topic file, or move code out of this file first.'
                    )
                elif after > FILE_BUDGET and (
                    before <= FILE_BUDGET or (baseline is not None and key not in baseline)
                ):
                    problems.append(
                        f'::error file={head_path}::{head_path} has {after} lines (limit {FILE_BUDGET}) '
                        'and has no SourceFileSizeBaseline.kt entry. Put the new code in a topic file, '
                        'or split this file first.'
                    )
                elif baseline is not None and key in baseline and after > baseline[key]:
                    limit = baseline[key]
                    problems.append(
                        f'::error file={head_path}::{head_path} has {after} lines, exceeding its '
                        f'SourceFileSizeBaseline.kt limit of {limit}. Put the new code in a topic file, '
                        'or split this file first.'
                    )
            elif after > FILE_BUDGET:
                problems.append(
                    f'::error file={head_path}::{head_path} is a new file with {after} lines '
                    f'(limit {FILE_BUDGET}) and has no SourceFileSizeBaseline.kt entry. '
                    f'Split it into focused topic files within the {FILE_BUDGET}-line budget.'
                )
        old += [(index, f) for f in functions(base)] if base_path else []
        new += [(index, f) for f in functions(head)] if head_path else []
    remaining = {(i, f.key, f.signature) for i, f in new}
    old_moves = [(i, f, (i, f.key, f.signature) not in remaining) for i, f in old]
    for index, function in new:
        problems += _function_growth(files[index][1], function, _baseline(old_moves, index, function))
    return problems


def growth(path: str, base: str, head: str, baseline: dict[str, int] | None = None) -> list[str]:
    """Problems in one file whose base version is `base` and head version is `head`."""
    return change_growth([(path, path, base, head)], baseline=baseline)


def _git(*args: str) -> str:
    return subprocess.run(['git', *args], check=True, capture_output=True, text=True).stdout


def comparison_base(base: str, develop: str | None) -> str:
    """The develop merge-base when HEAD carries develop commits that `base` lacks, else `base`."""
    if not develop:
        return base
    # After a master back-merge into develop, HEAD and develop can share several best
    # merge bases; any one that base lacks marks a release.
    for develop_base in _git('merge-base', '--all', 'HEAD', develop).split():
        ancestor = subprocess.run(['git', 'merge-base', '--is-ancestor', develop_base, base], capture_output=True)
        if ancestor.returncode not in (0, 1):
            raise subprocess.CalledProcessError(ancestor.returncode, ancestor.args, ancestor.stdout, ancestor.stderr)
        if ancestor.returncode == 1:
            return develop_base
    return base


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base', required=True, help='git revision to compare the working tree with')
    parser.add_argument('--develop', help='develop revision; set for changes into master (see above)')
    args = parser.parse_args(argv)
    _git('rev-parse', '--verify', '--quiet', f'{args.base}^{{commit}}')
    args.base = comparison_base(args.base, args.develop)
    status = _git('diff', '--name-status', '-z', '-M', args.base, '--', SOURCE_ROOT).split('\0')
    files = []
    k = 0
    while k < len(status) - 1:
        code = status[k]
        paths = status[k + 1:k + 3] if code[:1] in 'RC' else status[k + 1:k + 2]
        k += 1 + len(paths)
        base_path = paths[0] if code[:1] in 'MDR' else None
        head_path = paths[-1] if code[:1] in 'MARC' else None
        if not any(p and p.endswith('.kt') for p in (base_path, head_path)):
            continue
        base = _git('show', f'{args.base}:{base_path}') if base_path else ''
        head = ''
        if head_path:
            with open(head_path, encoding='utf-8') as handle:
                head = handle.read()
        files.append((base_path, head_path, base, head))
    baseline_file = Path(BASELINE)
    baseline = parse_baseline(baseline_file.read_text(encoding='utf-8')) if baseline_file.is_file() else None
    problems = change_growth(files, baseline=baseline)
    for problem in problems:
        print(problem)
    return 1 if problems else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
