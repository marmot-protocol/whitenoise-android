"""Rank the unchanged JVM test classes that a change to production Kotlin is most likely to break."""

from collections import Counter
from pathlib import Path
import re
import subprocess


IDENTIFIER = re.compile(r'\b[A-Za-z_]\w*\b')
DECLARATION = re.compile(
    r'^( {0,4})((?:(?:private|internal|public|protected|inline|override|suspend|data|sealed|abstract|open|enum|'
    r'value|tailrec|operator|infix|const|lateinit|inner|annotation|fun(?=\s+interface))\s+)*)'
    r'(?:fun\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?|(?:class|object|interface|val|var)\s+)(\w+)'
)
HUNK = re.compile(r'^@@ -\S+ \+(\d+)(?:,(\d+))? @@', re.MULTILINE)
SOURCE_TEXT_SCORE = 100
SAME_NAME_SCORE = 50
NAME_SCORE = 10
# A changed declaration counts fully, a caller of a changed private one a little less, and an
# enclosing class least, because most of its tests exercise other members.
CHANGED, CALLER, ENCLOSING = 1.0, 0.8, 0.3
MIN_NAME_LENGTH = 4


class Declaration:
    """One top-level or member declaration and the lines that it spans."""

    def __init__(self, name, start, end, indent, private):
        self.name, self.start, self.end, self.indent, self.private = name, start, end, indent, private

    def contains(self, line):
        """Tell whether a zero-based line belongs to this declaration."""
        return self.start <= line < self.end


def declarations(lines):
    """Find top-level and member declarations from their indentation."""
    found = [(index, match) for index, line in enumerate(lines) if (match := DECLARATION.match(line))]
    result = []
    for position, (start, match) in enumerate(found):
        indent = len(match[1])
        end = next((later for later, other in found[position + 1:] if len(other[1]) <= indent), len(lines))
        result.append(Declaration(match[3], start, end, indent, 'private' in match[2]))
    return result


def touched_names(text, touched_lines):
    """Map each non-private name that the touched lines can affect to its weight."""
    lines = text.split('\n')
    known = declarations(lines)
    hit = set()
    for line in touched_lines:
        owners = [item for item in known if item.contains(line)]
        if owners:
            hit.add(max(owners, key=lambda item: item.start))
    used = {item: set(IDENTIFIER.findall('\n'.join(lines[item.start:item.end]))) for item in known}
    reached, pending = set(hit), list(hit)
    while pending:
        current = pending.pop()
        if not current.private:
            continue
        for item in known:
            if item not in reached and current.name in used[item] and not item.contains(current.start):
                reached.add(item)
                pending.append(item)
    names = {}
    for item in reached:
        if not item.private:
            names[item.name] = max(names.get(item.name, 0), CHANGED if item in hit else CALLER)
    for item in known:
        if item.indent == 0 and not item.private and any(item.contains(other.start) for other in reached - {item}):
            names.setdefault(item.name, ENCLOSING)
    return {name: weight for name, weight in names.items() if len(name) >= MIN_NAME_LENGTH}


def rank_tests(changed, tests):
    """Order test paths by their link to `changed`, which maps a path to its text and touched lines."""
    names = {}
    for text, touched in changed.values():
        for name, weight in touched_names(text, touched).items():
            names[name] = max(names.get(name, 0), weight)
    mentions = {path: names.keys() & set(IDENTIFIER.findall(text)) for path, text in tests.items()}
    frequency = Counter(name for found in mentions.values() for name in found)
    file_names = {source: re.compile(rf'\b{re.escape(Path(source).name)}\b') for source in changed}
    scores = {}
    for path, text in tests.items():
        score = sum(names[name] * NAME_SCORE / frequency[name] for name in mentions[path])
        for source in changed:
            if file_names[source].search(text):  # Some tests read production sources as text.
                score += SOURCE_TEXT_SCORE
            elif Path(path).name.startswith(Path(source).stem):
                score += SAME_NAME_SCORE
        if score:
            scores[path] = score
    return sorted(scores, key=lambda path: (-scores[path], path))


def touched_lines(base, head, path, root):
    """List the zero-based lines of the new file next to or inside each changed hunk."""
    diff = subprocess.check_output(['git', 'diff', '--no-ext-diff', '-U0', base, head, '--', path],
                                   cwd=root, timeout=30).decode('utf-8')
    touched = set()
    for match in HUNK.finditer(diff):
        start, count = int(match[1]), int(match[2] or 1)
        touched.update(range(max(start - 1, 0), start - 1 + max(count, 1)))
    return touched
