#!/usr/bin/env python3
"""Validate the repository-owned White Noise Android manual test guide."""
from __future__ import annotations

import argparse
import functools
import json
import re
import subprocess
import sys
from pathlib import Path

try:
    from manual_test_fragments import (
        CASE_DIR, SURFACE_DIR, GUIDE_PATH, INVENTORY_PATH, ID_RE, DEFINITION_RE, FragmentError, definitions,
        extract_case, extract_source, load_guide, load_inventory, source_inventory, source_digest,
        historical_definitions, read_tree,
    )
except ModuleNotFoundError:
    from scripts.manual_test_fragments import (
        CASE_DIR, SURFACE_DIR, GUIDE_PATH, INVENTORY_PATH, ID_RE, DEFINITION_RE, FragmentError, definitions,
        extract_case, extract_source, load_guide, load_inventory, source_inventory, source_digest,
        historical_definitions, read_tree,
    )

ROOT = Path(__file__).resolve().parents[1]
GUIDE = ROOT / GUIDE_PATH
INVENTORY = ROOT / INVENTORY_PATH
README = ROOT / "README.md"
AGENTS = ROOT / "AGENTS.md"
MARMOTKIT_PIN = "app/src/main/marmotkit/MARMOT_VERSION"
CANDIDATE_RE = re.compile(r"^(?:\d+\.|[-*])\s*\[[^]]*]\s*\*\*|\*\*[A-Z]{3,4}-\d{3}")
ANNOTATION_RE = re.compile(r"@[A-Za-z_][A-Za-z0-9_.]*")
IDENTIFIER_RE = re.compile(r"(?:[A-Za-z_][A-Za-z0-9_]*|`[^`\n]+`)")
FUNCTION_MODIFIERS = {
    "abstract",
    "actual",
    "expect",
    "external",
    "final",
    "infix",
    "inline",
    "internal",
    "open",
    "operator",
    "override",
    "private",
    "protected",
    "public",
    "suspend",
    "tailrec",
}
REQUIRED_HEADINGS = [
    "# White Noise Android manual release testing",
    "## How to use this guide",
    "## Safety and test-data rules",
    "## Test matrix and prerequisites",
    "## Smoke pass",
    "## Full release checklist",
    "## Report a failure",
    "## Maintainer coverage map",
    "## Retired IDs",
]


def finding(path: Path, line: int, key: str, message: str) -> str:
    if path == GUIDE:
        key = f"assembled guide {key}"
    return f"{path.relative_to(ROOT)}:{line}: {key}: {message}"


def section_bounds(lines: list[str], heading: str) -> tuple[int, int]:
    start = next((i for i, line in enumerate(lines) if line == heading), -1)
    if start < 0:
        return -1, -1
    level = len(heading) - len(heading.lstrip("#"))
    end = len(lines)
    for i in range(start + 1, len(lines)):
        line = lines[i]
        if line.startswith("#") and len(line) - len(line.lstrip("#")) <= level:
            end = i
            break
    return start, end


def parse_guide(text: str) -> tuple[set[str], set[str], list[str]]:
    lines = text.splitlines()
    errors: list[str] = []
    positions = []
    for heading in REQUIRED_HEADINGS:
        matches = [i for i, line in enumerate(lines) if line == heading]
        if len(matches) != 1:
            errors.append(finding(GUIDE, matches[0] + 1 if matches else 0, "structure", f"expected exactly one {heading!r}"))
        positions.append(matches[0] if matches else -1)
    if any(a >= b for a, b in zip(positions, positions[1:]) if a >= 0 and b >= 0):
        errors.append(finding(GUIDE, 0, "structure", "required headings are out of order"))

    full_start, full_end = section_bounds(lines, "## Full release checklist")
    retired_start, retired_end = section_bounds(lines, "## Retired IDs")
    prefixes: set[str] = set()
    if full_start >= 0:
        for line in lines[full_start:full_end]:
            match = re.match(r"\| `([A-Z]{3,4})` \|", line)
            if match:
                prefixes.add(match.group(1))

    active: set[str] = set()
    current_h3 = None
    expected_ordinal = 1
    if full_start >= 0:
        for index in range(full_start + 1, full_end):
            line = lines[index]
            if line.startswith("### "):
                current_h3 = line
                expected_ordinal = 1
                continue
            if not line or line.startswith(" ") or line.startswith("|"):
                continue
            if CANDIDATE_RE.search(line):
                if "[x]" in line.lower():
                    errors.append(finding(GUIDE, index + 1, "checked-box", "canonical test boxes must remain unchecked"))
                match = DEFINITION_RE.fullmatch(line)
                if not match:
                    errors.append(finding(GUIDE, index + 1, "malformed-definition", "test item does not match the required action → expected-result grammar"))
                    continue
                if current_h3 is None:
                    errors.append(finding(GUIDE, index + 1, match.group("id"), "definition must be under an H3 checklist section"))
                ordinal = int(match.group(1))
                if ordinal != expected_ordinal:
                    errors.append(finding(GUIDE, index + 1, match.group("id"), f"ordinal {ordinal} should be {expected_ordinal} in this section"))
                expected_ordinal += 1
                test_id = match.group("id")
                if test_id in active:
                    errors.append(finding(GUIDE, index + 1, test_id, "duplicate active ID"))
                active.add(test_id)
                if test_id.split("-", 1)[0] not in prefixes:
                    errors.append(finding(GUIDE, index + 1, test_id, "prefix is not registered"))

    retired: set[str] = set()
    if retired_start >= 0:
        for index in range(retired_start + 1, retired_end):
            line = lines[index]
            if not line.startswith("|") or line.startswith("|---") or "| ID |" in line:
                continue
            cells = [cell.strip() for cell in line.strip("|").split("|")]
            if len(cells) != 4:
                errors.append(finding(GUIDE, index + 1, "retired", "retired row must have four columns"))
                continue
            test_id, retired_in, reason, superseded = cells
            if not ID_RE.fullmatch(test_id):
                errors.append(finding(GUIDE, index + 1, "retired", "invalid retired ID"))
                continue
            if not (re.fullmatch(r"#\d+", retired_in) or re.fullmatch(r"[0-9a-f]{40}", retired_in)):
                errors.append(finding(GUIDE, index + 1, test_id, "Retired in must be a PR number or 40-character SHA"))
            if not reason:
                errors.append(finding(GUIDE, index + 1, test_id, "retirement reason is empty"))
            if superseded != "—" and superseded not in active:
                errors.append(finding(GUIDE, index + 1, test_id, "Superseded by must be an active ID or —"))
            retired.add(test_id)
    for test_id in sorted(active & retired):
        errors.append(finding(GUIDE, 0, test_id, "ID cannot be both active and retired"))

    for prefix in sorted(prefixes):
        if not any(item.startswith(prefix + "-") for item in active):
            errors.append(finding(GUIDE, 0, prefix, "registered prefix has no active definition"))

    for index, line in enumerate(lines, 1):
        if retired_start >= 0 and retired_start < index - 1 < retired_end:
            continue
        for token in re.findall(r"`([A-Z]{3,4}-\d{3})`", line):
            if token != "XXX-000" and token not in active:
                errors.append(finding(GUIDE, index, token, "reference does not resolve to an active ID"))
    return active, retired, errors


def validate_links(errors: list[str]) -> None:
    target = "](docs/manual-release-testing.md)"
    readme_lines = README.read_text(encoding="utf-8").splitlines()
    start, end = section_bounds(readme_lines, "## Device Testing")
    if start < 0 or not any(target in line for line in readme_lines[start:end]):
        errors.append(finding(README, 0, "link", "Device Testing must link to docs/manual-release-testing.md"))
    if target not in AGENTS.read_text(encoding="utf-8"):
        errors.append(finding(AGENTS, 0, "link", "must link to docs/manual-release-testing.md"))


REQUIRED_INVENTORY_CATEGORIES = {
    "composable_surfaces",
    "settings_controls",
    "manifest_permissions",
    "android_entry_points",
}

# This is deliberately independent of the generated inventory. Every manifest
# permission and Android entry point must match its manually reviewed checklist
# ownership exactly, so regeneration cannot preserve a stale or unrelated ID.
SEMANTIC_OWNER_IDS = {
    "manifest_permissions": {
        "permission:android.permission.ACCESS_COARSE_LOCATION": {"MED-012"},
        "permission:android.permission.ACCESS_FINE_LOCATION": {"MED-012"},
        "permission:android.permission.ACCESS_NETWORK_STATE": {"INT-006", "INT-007"},
        "permission:android.permission.BIND_JOB_SERVICE": {"MED-022"},
        "permission:android.permission.BIND_QUICK_SETTINGS_TILE": {"NTF-058"},
        "permission:android.permission.CAMERA": {"MED-004"},
        "permission:android.permission.FOREGROUND_SERVICE": {"NTF-014", "TTS-001", "DIC-001"},
        "permission:android.permission.FOREGROUND_SERVICE_DATA_SYNC": {"MED-022"},
        "permission:android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK": {"TTS-001"},
        "permission:android.permission.FOREGROUND_SERVICE_MICROPHONE": {"DIC-001"},
        "permission:android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING": {"NTF-006", "NTF-014"},
        "permission:android.permission.FOREGROUND_SERVICE_SPECIAL_USE": {"NTF-006", "NTF-014"},
        "permission:android.permission.HIDE_OVERLAY_WINDOWS": {"SET-079"},
        "permission:android.permission.INTERNET": {"INT-006", "INT-007"},
        "permission:android.permission.POST_NOTIFICATIONS": {"NTF-001"},
        "permission:android.permission.POST_PROMOTED_NOTIFICATIONS": {"DIC-002"},
        "permission:android.permission.RECEIVE_BOOT_COMPLETED": {"NTF-014"},
        "permission:android.permission.RECORD_AUDIO": {"MED-008", "DIC-001"},
        "permission:android.permission.RUN_USER_INITIATED_JOBS": {"MED-022"},
        "permission:android.permission.REQUEST_INSTALL_PACKAGES": {"MED-018", "SYS-008"},
        "permission:android.permission.VIBRATE": {"GRP-016"},
        "permission:android.permission.WAKE_LOCK": {"NTF-014", "TTS-001"},
    },
    "android_entry_points": {
        "intent:*/*": {"SYS-004", "SYS-005"},
        "intent:${deepLinkScheme}": {"SYS-006"},
        "intent:android.intent.action.BOOT_COMPLETED": {"NTF-014"},
        "intent:android.intent.action.MAIN": {"INT-001", "INT-002"},
        "intent:android.intent.action.MY_PACKAGE_REPLACED": {"NTF-014", "SYS-008"},
        "intent:android.intent.action.SEND": {"SYS-004", "SYS-005"},
        "intent:android.intent.action.SEND_MULTIPLE": {"SYS-004", "SYS-005"},
        "intent:android.intent.action.TTS_SERVICE": {"TTS-001", "TTS-002"},
        "intent:android.service.quicksettings.action.QS_TILE_PREFERENCES": {"NTF-058"},
        "intent:android.intent.action.VIEW": {"SYS-006"},
        "intent:android.intent.category.BROWSABLE": {"SYS-006"},
        "intent:android.intent.category.DEFAULT": {"SYS-004", "SYS-006"},
        "intent:android.intent.category.LAUNCHER": {"INT-001", "INT-002"},
        "intent:android.speech.RecognitionService": {"DIC-001", "DIC-002"},
        "intent:android.speech.action.RECOGNIZE_SPEECH": {"DIC-001", "DIC-002"},
        "intent:com.google.firebase.MESSAGING_EVENT": {"NTF-002", "NTF-003", "NTF-006", "NTF-019", "NTF-020"},
        "intent:marmot": {"SYS-006"},
        "intent:nostrsigner": {"ONB-010", "ONB-011", "ONB-012"},
        "android-direct-share:conversation-shortcuts": {"SYS-011"},
        "Generation-specific notification group dismissal": {"NTF-026"},
        "Notification profile Quick Settings tile": {"NTF-058"},
        "Permissionless multimedia decoder service": {"MED-031"},
        "Permissionless explicit animation worker": {"MED-032"},
        "Outbound single- and multi-file receiver discovery": {"MED-016"},
        "MainActivity opts in to Android platform Back callbacks": {"MSG-004", "MSG-005", "CON-005"},
    },
}


class ComposableDiscoveryError(ValueError):
    """A declaration-like @Composable site could not be parsed safely."""


def skip_kotlin_trivia(text: str, offset: int) -> int:
    """Skip whitespace and comments without treating declaration text as trivia."""
    while offset < len(text):
        if text[offset].isspace():
            offset += 1
        elif text.startswith("//", offset):
            newline = text.find("\n", offset + 2)
            offset = len(text) if newline < 0 else newline + 1
        elif text.startswith("/*", offset):
            end = text.find("*/", offset + 2)
            offset = len(text) if end < 0 else end + 2
        else:
            break
    return offset


def consume_kotlin_annotation(text: str, offset: int) -> int | None:
    """Consume one annotation, including balanced multiline argument syntax."""
    match = ANNOTATION_RE.match(text, offset)
    if not match:
        return None
    offset = skip_kotlin_trivia(text, match.end())
    if offset >= len(text) or text[offset] != "(":
        return offset

    depth = 0
    quote: str | None = None
    while offset < len(text):
        if quote:
            if quote == '"""' and text.startswith(quote, offset):
                quote = None
                offset += 3
            elif quote != '"""' and text[offset] == "\\":
                offset += 2
            elif quote != '"""' and text[offset] == quote:
                quote = None
                offset += 1
            else:
                offset += 1
            continue
        if text.startswith('"""', offset):
            quote = '"""'
            offset += 3
        elif text[offset] in {'"', "'"}:
            quote = text[offset]
            offset += 1
        elif text.startswith("//", offset):
            newline = text.find("\n", offset + 2)
            offset = len(text) if newline < 0 else newline + 1
        elif text.startswith("/*", offset):
            end = text.find("*/", offset + 2)
            offset = len(text) if end < 0 else end + 2
        elif text[offset] == "(":
            depth += 1
            offset += 1
        elif text[offset] == ")":
            depth -= 1
            offset += 1
            if depth == 0:
                return offset
        else:
            offset += 1
    return None


def consume_kotlin_type_parameters(text: str, offset: int) -> int | None:
    """Consume a balanced Kotlin type-parameter list beginning at ``<``."""
    if offset >= len(text) or text[offset] != "<":
        return None
    depth = 0
    quote: str | None = None
    while offset < len(text):
        if quote:
            if text[offset] == "\\":
                offset += 2
            elif text[offset] == quote:
                quote = None
                offset += 1
            else:
                offset += 1
            continue
        if text[offset] in {'"', "'"}:
            quote = text[offset]
            offset += 1
        elif text.startswith("//", offset):
            newline = text.find("\n", offset + 2)
            offset = len(text) if newline < 0 else newline + 1
        elif text.startswith("/*", offset):
            end = text.find("*/", offset + 2)
            offset = len(text) if end < 0 else end + 2
        elif text[offset] == "<":
            depth += 1
            offset += 1
        elif text[offset] == ">":
            depth -= 1
            offset += 1
            if depth == 0:
                return offset
        else:
            offset += 1
    return None


def consume_kotlin_string(text: str, offset: int) -> int:
    """Consume a Kotlin string or character literal, including nested string templates."""
    if text.startswith('"""', offset):
        delimiter = '"""'
        cursor = offset + 3
    else:
        delimiter = text[offset]
        cursor = offset + 1

    while cursor < len(text):
        if delimiter != "'" and text.startswith("${", cursor):
            cursor = consume_kotlin_template_expression(text, cursor + 2)
        elif text.startswith(delimiter, cursor):
            return cursor + len(delimiter)
        elif delimiter != '"""' and text[cursor] == "\\":
            cursor += 2
        else:
            cursor += 1
    return len(text)


def consume_kotlin_template_expression(text: str, offset: int) -> int:
    """Consume a balanced ``${...}`` body, including literals and nested templates."""
    depth = 1
    while offset < len(text):
        if text.startswith("//", offset):
            newline = text.find("\n", offset + 2)
            offset = len(text) if newline < 0 else newline + 1
        elif text.startswith("/*", offset):
            offset += 2
            comment_depth = 1
            while offset < len(text) and comment_depth:
                if text.startswith("/*", offset):
                    comment_depth += 1
                    offset += 2
                elif text.startswith("*/", offset):
                    comment_depth -= 1
                    offset += 2
                else:
                    offset += 1
        elif text.startswith('"""', offset) or text[offset] in {'"', "'"}:
            offset = consume_kotlin_string(text, offset)
        elif text[offset] == "{":
            depth += 1
            offset += 1
        elif text[offset] == "}":
            depth -= 1
            offset += 1
            if depth == 0:
                return offset
        else:
            offset += 1
    return len(text)


@functools.lru_cache(maxsize=None)
def kotlin_code_mask(text: str) -> str:
    """Blank Kotlin comments and literals while preserving source offsets."""
    masked = list(text)
    offset = 0
    while offset < len(text):
        if text.startswith("//", offset):
            end = text.find("\n", offset + 2)
            end = len(text) if end < 0 else end
        elif text.startswith("/*", offset):
            end = offset + 2
            depth = 1
            while end < len(text) and depth:
                if text.startswith("/*", end):
                    depth += 1
                    end += 2
                elif text.startswith("*/", end):
                    depth -= 1
                    end += 2
                else:
                    end += 1
        elif text.startswith('"""', offset) or text[offset] in {'"', "'"}:
            end = consume_kotlin_string(text, offset)
        else:
            offset += 1
            continue
        for index in range(offset, min(end, len(text))):
            if text[index] != "\n":
                masked[index] = " "
        offset = end
    return "".join(masked)


def composable_declaration_name(text: str, offset: int) -> str | None:
    """Parse one annotated function and return its inventory surface name."""
    declaration_start = offset
    while True:
        token = IDENTIFIER_RE.match(text, offset)
        if token is None:
            return None
        value = token.group(0).strip("`")
        if value == "fun":
            offset = skip_kotlin_trivia(text, token.end())
            break
        if value not in FUNCTION_MODIFIERS:
            return None
        offset = skip_kotlin_trivia(text, token.end())

    if offset < len(text) and text[offset] == "<":
        type_parameters_end = consume_kotlin_type_parameters(text, offset)
        if type_parameters_end is None:
            line = text.count("\n", 0, declaration_start) + 1
            raise ComposableDiscoveryError(f"line {line}: cannot parse @Composable function type parameters")
        offset = skip_kotlin_trivia(text, type_parameters_end)

    identifier = r"(?:[A-Za-z_][A-Za-z0-9_]*|`[^`\n]+`)"
    receiver_atom = rf"{identifier}(?:\s*<[^<>()\n]+>)?\??"
    qualified_re = re.compile(
        rf"(?P<qualified>{receiver_atom}(?:\s*\.\s*{identifier})*)\s*\("
    )
    match = qualified_re.match(text, offset)
    if match is None:
        line = text.count("\n", 0, declaration_start) + 1
        raise ComposableDiscoveryError(f"line {line}: cannot parse @Composable function declaration")

    qualified = re.sub(r"\s*\.\s*", ".", match.group("qualified")).replace("`", "")
    function_name = qualified.rsplit(".", 1)[-1]
    if "." in qualified or (function_name and function_name[0].isupper()):
        return qualified
    return None


def composable_names(text: str) -> set[str]:
    """Find visual and receiver-qualified Compose function declarations."""
    return set(_composable_names(text))


@functools.lru_cache(maxsize=None)
def _composable_names(text: str) -> frozenset[str]:
    found: set[str] = set()
    for composable in re.finditer(r"@Composable\b", kotlin_code_mask(text)):
        offset = skip_kotlin_trivia(text, composable.end())
        while offset < len(text) and text[offset] == "@":
            annotation_end = consume_kotlin_annotation(text, offset)
            if annotation_end is None:
                line = text.count("\n", 0, offset) + 1
                raise ComposableDiscoveryError(f"line {line}: cannot parse annotation after @Composable")
            offset = skip_kotlin_trivia(text, annotation_end)
        name = composable_declaration_name(text, offset)
        if name:
            found.add(name)
    return frozenset(found)


def current_composable_surfaces() -> set[tuple[str, str]]:
    source_root = ROOT / "app/src/main/java/dev/ipf/whitenoise/android"
    found: set[tuple[str, str]] = set()
    for source in source_root.rglob("*.kt"):
        text = source.read_text(encoding="utf-8")
        relative = str(source.relative_to(ROOT))
        for name in composable_names(text):
            found.add((relative, name))
    return found


def validate_inventory(active: set[str], errors: list[str]) -> None:
    try:
        data = load_inventory(ROOT, str(INVENTORY.relative_to(ROOT)))
    except (OSError, ValueError) as exc:
        errors.append(finding(INVENTORY, 0, "inventory", f"cannot read inventory: {exc}"))
        return
    categories = data.get("categories")
    if not isinstance(categories, dict):
        errors.append(finding(INVENTORY, 0, "categories", "inventory must contain a categories object"))
        return
    for category in sorted(REQUIRED_INVENTORY_CATEGORIES - set(categories)):
        errors.append(finding(INVENTORY, 0, category, "required inventory category is missing"))
    listed_composables = {
        (entry.get("source", ""), entry.get("surface", ""))
        for entry in categories.get("composable_surfaces", [])
    }
    for source, surface in sorted(current_composable_surfaces() - listed_composables):
        errors.append(
            finding(
                INVENTORY,
                0,
                surface,
                f"current composable from {source} is missing from the inventory",
            )
        )
    seen: set[tuple[str, str, str]] = set()
    ownership: dict[tuple[str, str], set[str]] = {}
    for category, entries in categories.items():
        if not entries:
            errors.append(finding(INVENTORY, 0, category, "category is empty"))
        for entry in entries:
            key = (category, entry.get("source", ""), entry.get("surface", ""))
            if key in seen:
                errors.append(finding(INVENTORY, 0, entry.get("surface", "inventory"), "duplicate surface entry for the same source"))
            seen.add(key)
            source = ROOT / entry.get("source", "")
            if not source.is_file():
                errors.append(finding(INVENTORY, 0, entry.get("surface", "inventory"), "source file does not exist"))
                continue
            anchor = entry.get("anchor")
            if anchor and anchor not in source.read_text(encoding="utf-8"):
                errors.append(finding(INVENTORY, 0, entry.get("surface", "inventory"), "source anchor no longer exists"))
            test_ids = entry.get("test_ids")
            coverage_exception = entry.get("coverage_exception")
            if not isinstance(test_ids, list):
                errors.append(finding(INVENTORY, 0, entry.get("surface", "inventory"), "test_ids must be a list"))
                test_ids = []
            if not test_ids and not (isinstance(coverage_exception, str) and coverage_exception.strip()):
                errors.append(
                    finding(
                        INVENTORY,
                        0,
                        entry.get("surface", "inventory"),
                        "inventory entry must own at least one active test ID or have a reason-bearing coverage_exception",
                    )
                )
            for test_id in test_ids:
                ownership.setdefault((category, entry.get("surface", "")), set()).add(test_id)
                if test_id not in active:
                    errors.append(finding(INVENTORY, 0, test_id, "inventory reference does not resolve to an active ID"))
    for entry in data.get("discovery_exceptions", []):
        if not entry.get("reason"):
            errors.append(finding(INVENTORY, 0, entry.get("surface", "exception"), "discovery exception needs a reason"))
    semantic_categories = {"manifest_permissions", "android_entry_points"}
    semantic_surfaces_seen: dict[str, set[str]] = {category: set() for category in semantic_categories}
    for category, entries in categories.items():
        for entry in entries:
            surface = entry.get("surface", "")
            expected = SEMANTIC_OWNER_IDS.get(category, {}).get(surface)
            if category in semantic_categories and expected is None:
                errors.append(finding(INVENTORY, 0, surface, "missing independently reviewed semantic owner mapping"))
                continue
            if category in semantic_categories:
                semantic_surfaces_seen[category].add(surface)
            if expected is not None and ownership.get((category, surface), set()) != expected:
                errors.append(
                    finding(
                        INVENTORY,
                        0,
                        surface,
                        f"semantic owner mismatch; expected exactly: {', '.join(sorted(expected))}",
                    )
                )
    for category, mappings in SEMANTIC_OWNER_IDS.items():
        if category not in categories:
            continue
        for surface in sorted(set(mappings) - semantic_surfaces_seen.get(category, set())):
            errors.append(
                finding(INVENTORY, 0, surface, f"mapped semantic surface is missing from {category} inventory")
            )


def parse_revision_guide(revision: str) -> tuple[set[str], set[str]]:
    # Preserve IDs without requiring the broken base to satisfy current rules.
    # Unreadable history and malformed fragment identities still fail closed.
    active = set(historical_definitions(ROOT, revision))
    lines = read_tree(ROOT, revision, GUIDE_PATH).splitlines()
    start, end = section_bounds(lines, "## Retired IDs")
    retired = set()
    if start >= 0:
        for line in lines[start + 1:end]:
            if match := re.match(r"^\|\s*([A-Z]{3,4}-\d{3})\s*\|", line):
                retired.add(match[1])
    return active, retired


def validate_history(base: str, active: set[str], retired: set[str], errors: list[str]) -> None:
    try:
        previous = parse_revision_guide(base)
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        errors.append(finding(GUIDE, 0, "history", str(exc)))
        return
    old_active, old_retired = previous
    for test_id in sorted(old_active - active - retired):
        errors.append(finding(GUIDE, 0, test_id, "prior active ID was removed without retirement"))
    for test_id in sorted(old_retired - retired):
        errors.append(finding(GUIDE, 0, test_id, "prior retired ID must remain retired"))
    maxima: dict[str, int] = {}
    for test_id in old_active | old_retired:
        prefix, suffix = test_id.split("-")
        maxima[prefix] = max(maxima.get(prefix, 0), int(suffix))
    for test_id in sorted(active - old_active):
        prefix, suffix = test_id.split("-")
        if int(suffix) <= maxima.get(prefix, 0):
            errors.append(finding(GUIDE, 0, test_id, "new ID must append above the previous prefix maximum"))


USER_FACING_SOURCE_PREFIXES = (
    # Conservatively gate every Android source-set file. User-visible behavior
    # can enter through Kotlin, manifests, resources, or flavor/debug/staging
    # overlays, and a narrower path allow-list silently misses new surfaces.
    "app/src/",
)
USER_FACING_SOURCE_FILES = {
    "app/src/main/AndroidManifest.xml",
    "app/src/main/java/dev/ipf/whitenoise/android/MainActivity.kt",
    "app/src/main/java/dev/ipf/whitenoise/android/WhiteNoiseApplication.kt",
}


def is_user_facing_source(path: str) -> bool:
    """Return whether an Android source-set path can affect shipped behavior."""
    if path in USER_FACING_SOURCE_FILES:
        return True
    if not path.startswith(USER_FACING_SOURCE_PREFIXES):
        return False
    source_set = path.removeprefix("app/src/").split("/", 1)[0]
    is_test_source_set = any(
        source_set == prefix
        or (source_set.startswith(prefix) and source_set[len(prefix) : len(prefix) + 1].isupper())
        for prefix in ("test", "androidTest")
    )
    return not is_test_source_set


def maintenance_files_missing(changed: set[str]) -> set[str]:
    has_user_facing_change = any(is_user_facing_source(path) for path in changed)
    if not has_user_facing_change:
        return set()
    missing = {GUIDE_PATH, INVENTORY_PATH} - changed
    if any(re.fullmatch(rf"{CASE_DIR}/[A-Z]{{3,4}}-\d{{3}}\.md", path) for path in changed):
        missing.discard(GUIDE_PATH)
    if any(path.startswith(SURFACE_DIR + "/") and path.endswith(".json") for path in changed):
        missing.discard(INVENTORY_PATH)
    return missing


def added_surface_tokens(diff: str) -> list[tuple[str, str]]:
    """Return new user-facing symbols that must be anchored in the inventory."""
    current = ""
    found: list[tuple[str, str]] = []
    for line in diff.splitlines():
        if line.startswith("+++ b/"):
            current = line[6:]
            continue
        if not is_user_facing_source(current) or not line.startswith("+") or line.startswith("+++"):
            continue
        added = line[1:]
        for name in re.findall(r"fun\s+([A-Z][A-Za-z0-9_]*(?:Screen|Dialog|Sheet|Picker|Viewer|Bar|Pane|Content))\s*\(", added):
            found.append((current, f"fun {name}("))
        for name in re.findall(r"R\.string\.([a-zA-Z0-9_]+)", added):
            found.append((current, f"R.string.{name}"))
        if current.endswith("AndroidManifest.xml"):
            for token in re.findall(r"android\.(?:permission|intent)\.[A-Za-z0-9_.]+", added):
                found.append((current, token))
            for token in re.findall(r'android:(?:scheme|mimeType)="([^"$]+)"', added):
                found.append((current, token))
    return sorted(set(found))


def inventory_anchor_index() -> set[tuple[str, str]]:
    data = load_inventory(ROOT, str(INVENTORY.relative_to(ROOT)))
    return {
        (entry.get("source", ""), entry.get("anchor", ""))
        for entries in data.get("categories", {}).values()
        for entry in entries
    }


def validate_fragment_maintenance(base: str, changed: set[str], errors: list[str]) -> None:
    """A fragment must change effective coverage of this PR's production source."""
    sources = {path for path in changed if is_user_facing_source(path)}
    if not sources:
        return
    try:
        current_inventory = load_inventory(ROOT)
        old_inventory = load_inventory(ROOT, revision=base, check_legacy_hash=False)
        affected_ids = set()
        changed_mappings = set()
        for source in sources:
            old = source_inventory(old_inventory, source)
            current = source_inventory(current_inventory, source)
            if source_digest(old_inventory, source) != source_digest(current_inventory, source):
                changed_mappings.add(source)
            for data in (old, current):
                for entries in data["categories"].values():
                    for entry in entries:
                        affected_ids.update(entry.get("test_ids", []))
        if INVENTORY_PATH not in changed and not any(
            f"{SURFACE_DIR}/{source}.json" in changed for source in changed_mappings
        ):
            errors.append(finding(INVENTORY, 0, "maintenance", "fragment must change effective coverage for a changed production source"))
        if GUIDE_PATH not in changed:
            old_cases = historical_definitions(ROOT, base)
            current_cases = definitions(load_guide(ROOT))
            if not any(
                f"{CASE_DIR}/{test_id}.md" in changed and old_cases.get(test_id) != current_cases.get(test_id)
                for test_id in affected_ids
            ):
                errors.append(finding(GUIDE, 0, "maintenance", "fragment must change an effective scenario referenced by affected coverage"))
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        errors.append(finding(GUIDE, 0, "maintenance", str(exc)))


def validate_marmotkit_upgrade(base: str, errors: list[str]) -> bool:
    """Require upgrade coverage for every new pin and an adoption record for release candidates."""
    versions = []
    for revision in (base, None):
        matches = re.findall(r"^artifact-id=(\S+)$", read_tree(ROOT, revision, MARMOTKIT_PIN), re.MULTILINE)
        if len(matches) != 1:
            raise FragmentError(f"{MARMOTKIT_PIN}: expected one artifact-id")
        versions.append(matches[0])
    previous, candidate = versions
    if previous == candidate:
        return False

    if "-rc." in candidate:
        record = "docs/updating-marmotkit.md"
        heading = f"### Staging candidate {candidate}"
        if not (ROOT / record).is_file() or heading not in read_tree(ROOT, None, record).splitlines():
            errors.append(finding(ROOT / record, 0, candidate, f"record build evidence under {heading}"))

    case_id = "INT-010"
    scenario = definitions(load_guide(ROOT)).get(case_id, "")
    previous_scenario = historical_definitions(ROOT, base).get(case_id, "")
    candidate_intro = rf"\bFor (?:official )?MarmotKit `?{re.escape(candidate)}`?(?=[,\s])"
    if scenario == previous_scenario or not re.search(candidate_intro, scenario):
        errors.append(finding(GUIDE, 0, case_id, f"update the upgrade instructions for MarmotKit {candidate}"))

    coverage = source_inventory(load_inventory(ROOT), MARMOTKIT_PIN)
    if not any(case_id in entry.get("test_ids", [])
               for entries in coverage["categories"].values() for entry in entries):
        errors.append(finding(INVENTORY, 0, case_id, f"map {MARMOTKIT_PIN} to the upgrade scenario"))
    return True


def validate_changed_surface_contract(base: str, errors: list[str]) -> None:
    """Validate guide maintenance and inventory anchors against the tested base."""
    result = subprocess.run(
        ["git", "diff", "--name-only", "--diff-filter=ACDMRTUXB", base, "--"],
        cwd=ROOT,
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        errors.append(finding(GUIDE, 0, "maintenance", f"cannot compare changed files with {base}"))
        return
    changed = set(result.stdout.splitlines())
    if MARMOTKIT_PIN in changed and validate_marmotkit_upgrade(base, errors):
        changed.remove(MARMOTKIT_PIN)
    missing = maintenance_files_missing(changed)
    for path in sorted(missing):
        errors.append(finding(GUIDE, 0, "maintenance", f"user-facing source changed without updating {path}"))
    if not missing and any(path.startswith((CASE_DIR + "/", SURFACE_DIR + "/")) for path in changed):
        validate_fragment_maintenance(base, changed, errors)
    diff_result = subprocess.run(
        ["git", "diff", "--unified=0", base, "--", "app/src"],
        cwd=ROOT,
        capture_output=True,
        text=True,
    )
    if diff_result.returncode != 0:
        errors.append(finding(GUIDE, 0, "maintenance", f"cannot inspect added surfaces against {base}"))
        return
    anchors = inventory_anchor_index()
    for source, token in added_surface_tokens(diff_result.stdout):
        if (source, token) not in anchors:
            errors.append(
                finding(
                    INVENTORY,
                    0,
                    token,
                    f"new user-facing token from {source} is not anchored in the inventory",
                )
            )


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base")
    parser.add_argument("--output-dir", type=Path)
    extraction = parser.add_mutually_exclusive_group()
    extraction.add_argument("--extract-case")
    extraction.add_argument("--extract-source")
    args = parser.parse_args()
    try:
        if args.extract_case or args.extract_source:
            if args.base or args.output_dir:
                raise FragmentError("extraction cannot be combined with validation/output options")
            if args.extract_case:
                extract_case(ROOT, args.extract_case)
            else:
                extract_source(ROOT, args.extract_source)
            return 0
        guide = load_guide(ROOT, str(GUIDE.relative_to(ROOT)))
        active, retired, errors = parse_guide(guide)
        validate_links(errors)
        validate_inventory(active, errors)
        if args.base:
            validate_history(args.base, active, retired, errors)
            validate_changed_surface_contract(args.base, errors)
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        print(f"manual test inputs: {exc}")
        return 1
    if errors:
        print("\n".join(errors))
        return 1
    if args.output_dir:
        args.output_dir.mkdir(parents=True, exist_ok=True)
        (args.output_dir / "manual-release-testing.md").write_text(guide, encoding="utf-8")
        (args.output_dir / "manual-release-testing-surfaces.json").write_text(
            json.dumps(load_inventory(ROOT), indent=2, ensure_ascii=False) + "\n", encoding="utf-8",
        )
    print(f"manual test guide OK: {len(active)} active IDs, {len(retired)} retired IDs")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
