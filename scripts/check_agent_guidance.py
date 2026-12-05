"""Validate the repository's portable agent instructions without network or model calls."""

from __future__ import annotations

import re
from collections import Counter
from pathlib import Path
from urllib.parse import unquote, urlsplit

import yaml


SKILLS = Path(".agents/skills")
REQUIRED_SKILLS = {"issue-intake", "change-validation", "pr-review"}
ADAPTERS = {"CLAUDE.md": "AGENTS.md", ".claude/skills": "../.agents/skills"}
ENTRY_POINTS = [Path(path) for path in ("AGENTS.md", "CONTRIBUTING.md", ".agents/README.md", ".github/copilot-instructions.md")]
CODE_SPAN = re.compile(r"(?<!`)(?P<code>`+)(?!`)[^\r\n]*?(?<!`)(?P=code)(?!`)")
MARKDOWN_TOKEN = re.compile(
    r"^ {0,3}(?:(?P<ticks>`{3,})[^`\r\n]*|(?P<tildes>~{3,})[^\r\n]*)\r?(?:\n|\Z)|<!--|"
    + CODE_SPAN.pattern,
    re.MULTILINE,
)
LINK = re.compile(r"\]\(\s*(?:<([^>]+)>|([^\s)]+))[^)\n]*\)")
HEADING = re.compile(r"^ {0,3}#{1,6}[ \t]+(.+?)\s*#*\s*$", re.MULTILINE)
EXPLICIT_ANCHOR = re.compile(r'<a\s+(?:id|name)=["\']([^"\']+)["\']', re.IGNORECASE)


def skill_errors(skill: Path) -> list[str]:
    """Check the required Agent Skills frontmatter and the canonical directory name."""
    text = skill.read_text(encoding="utf-8")
    frontmatter = re.match(r"\A---\r?\n(.*?)\r?\n---(?:\r?\n|$)", text, re.DOTALL)
    if frontmatter is None:
        return ["missing YAML frontmatter"]
    try:
        metadata = yaml.safe_load(frontmatter[1])
    except yaml.YAMLError:
        return ["invalid YAML frontmatter"]
    if not isinstance(metadata, dict):
        return ["frontmatter must contain a mapping"]
    errors = []
    name = metadata.get("name")
    valid_name = (
        isinstance(name, str)
        and name == skill.parent.name
        and len(name) <= 64
        and re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", name)
    )
    if not valid_name:
        errors.append("name must match its directory and use 1–64 lowercase letters, digits or hyphens")
    description = metadata.get("description")
    if not isinstance(description, str) or not description.strip() or len(description) > 1024:
        errors.append("description must contain 1–1024 characters of text")
    return errors


def visible_markdown(text: str) -> str:
    """Mask fenced examples and HTML comments while preserving line boundaries."""
    chunks = []
    offset = 0
    while opening := MARKDOWN_TOKEN.search(text, offset):
        chunks.append(text[offset:opening.start()])
        if opening["code"]:
            chunks.append(opening[0])
            offset = opening.end()
            continue
        fence = opening["ticks"] or opening["tildes"]
        if fence:
            closer = re.compile(rf"^ {{0,3}}{fence[0]}{{{len(fence)},}}[ \t]*\r?$", re.MULTILINE)
            closing = closer.search(text, opening.end())
            offset = closing.end() if closing else len(text)
        else:
            comment_end = text.find("-->", opening.end())
            offset = comment_end + 3 if comment_end != -1 else len(text)
        chunks.append(re.sub(r"[^\r\n]", " ", text[opening.start():offset]))
    chunks.append(text[offset:])
    return "".join(chunks)


def anchors(text: str) -> set[str]:
    """Recognize ATX headings and explicit HTML anchors used by project guides."""
    text = visible_markdown(text)
    found = set(EXPLICIT_ANCHOR.findall(CODE_SPAN.sub("", text)))
    seen: Counter[str] = Counter()
    for heading in HEADING.findall(text):
        label = re.sub(r"\[([^]]+)\]\([^)]+\)", r"\1", heading)
        slug = re.sub(r"[^\w\s-]", "", label.lower()).replace(" ", "-")
        suffix = seen[slug]
        seen[slug] += 1
        found.add(f"{slug}-{suffix}" if suffix else slug)
    return found


def link_errors(root: Path, source: Path, text: str) -> list[str]:
    """Check local targets and Markdown anchors while leaving external links to readers."""
    errors = []
    visible_links = CODE_SPAN.sub("", visible_markdown(text))
    for enclosed, bare in LINK.findall(visible_links):
        reference = enclosed or bare
        try:
            url = urlsplit(reference)
        except ValueError:
            errors.append(f"invalid link target {reference}")
            continue
        if url.scheme or url.netloc:
            continue
        target = (source.parent / unquote(url.path)).resolve() if url.path else source
        if not target.is_relative_to(root) or not target.exists():
            errors.append(f"missing or out-of-tree local target {reference}")
        elif url.fragment and target.suffix.lower() == ".md":
            if unquote(url.fragment) not in anchors(target.read_text(encoding="utf-8")):
                errors.append(f"missing Markdown anchor {reference}")
    return errors


def validate(root: Path) -> list[str]:
    """Find missing skills, invalid references and drift in the existing tool adapters."""
    root = root.resolve()
    errors = []
    for adapter, expected in ADAPTERS.items():
        path = root / adapter
        if not path.is_symlink() or str(path.readlink()) != expected or not path.exists():
            errors.append(f"{adapter}: expected a working symlink to {expected}")

    skills = sorted((root / SKILLS).glob("*/SKILL.md"))
    for missing in sorted(REQUIRED_SKILLS - {skill.parent.name for skill in skills}):
        errors.append(f"{SKILLS / missing / 'SKILL.md'}: required skill is missing")
    for skill in [skill for skill in skills if skill.is_file() and not skill.is_symlink()]:
        errors.extend(f"{skill.relative_to(root)}: {error}" for error in skill_errors(skill))

    for source in [*(root / path for path in ENTRY_POINTS), *skills]:
        label = source.relative_to(root)
        if not source.is_file() or source.is_symlink():
            errors.append(f"{label}: contributor guidance must be a regular file")
            continue
        text = source.read_text(encoding="utf-8")
        if label == Path(".github/copilot-instructions.md") and "(../AGENTS.md)" not in text:
            errors.append(f"{label}: missing canonical AGENTS.md pointer")
        errors.extend(f"{label}: {error}" for error in link_errors(root, source, text))
    return errors


def main() -> int:
    """Report guidance contract failures from the current checkout."""
    errors = validate(Path(__file__).resolve().parents[1])
    if errors:
        print("\n".join(errors))
        return 1
    print("Portable agent guidance OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
