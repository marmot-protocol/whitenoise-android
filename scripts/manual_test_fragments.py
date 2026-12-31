"""Assemble small, source-owned manual-test inputs over the legacy guide."""
from __future__ import annotations

import hashlib
import io
import json
import re
import subprocess
from pathlib import Path, PurePosixPath

CASE_DIR = "docs/manual-release-testing/cases"
SURFACE_DIR = "docs/manual-release-testing/surfaces"
GUIDE_PATH = "docs/manual-release-testing.md"
INVENTORY_PATH = "docs/manual-release-testing-surfaces.json"
ID_RE = re.compile(r"[A-Z]{3,4}-\d{3}")
DEFINITION_RE = re.compile(
    r"^(\d+)\. \[ \] \*\*(?P<id>[A-Z]{3,4}-\d{3}) — (?P<title>[^*]+)\*\* — "
    r"(?P<body>.+?) → \*\*Expected:\*\* (?P<expected>.+)$"
)
HEADER_RE = re.compile(r"<!-- legacy-sha256: ([0-9a-f]{64}|none) -->")
HISTORICAL_DEFINITION_RE = re.compile(r"^\d+\.\s*\[[^]]*]\s*\*\*(?P<id>[A-Z]{3,4}-\d{3})\s+—")


class FragmentError(ValueError):
    """An input is malformed, ambiguous, or would mask a legacy update."""


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise FragmentError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def decode_inventory(text: str) -> dict:
    data = json.loads(text, object_pairs_hook=unique_object)
    if not isinstance(data, dict) or not isinstance(data.get("categories"), dict):
        raise FragmentError("inventory must contain a categories object")
    seen = set()
    for category, entries in data["categories"].items():
        if not isinstance(entries, list) or any(not isinstance(e, dict) for e in entries):
            raise FragmentError(f"{category}: entries must be objects in a list")
        for entry in entries:
            key = (category, entry.get("source", ""), entry.get("surface", ""))
            if any(not isinstance(v, str) for v in key):
                raise FragmentError("source and surface must be strings")
            if key in seen:
                raise FragmentError(f"duplicate surface entry for the same source: {key}")
            seen.add(key)
            if "test_ids" in entry and (
                not isinstance(entry["test_ids"], list)
                or any(not isinstance(test_id, str) for test_id in entry["test_ids"])
            ):
                raise FragmentError("test_ids must be a list of strings")
    exceptions = data.get("discovery_exceptions", [])
    if not isinstance(exceptions, list) or any(not isinstance(e, dict) for e in exceptions):
        raise FragmentError("discovery_exceptions must be a list of objects")
    return data


def digest(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def canonical_definition(line: str) -> str:
    return re.sub(r"^\d+\.", "1.", line)


def definitions(text: str) -> dict[str, str]:
    result = {}
    for line in text.splitlines():
        if match := DEFINITION_RE.fullmatch(line):
            test_id = match["id"]
            if test_id in result:
                raise FragmentError(f"duplicate active ID: {test_id}")
            result[test_id] = canonical_definition(line)
    return result


def source_inventory(data: dict, source: str) -> dict:
    return {
        "categories": {
            category: [e for e in entries if e.get("source") == source]
            for category, entries in sorted(data["categories"].items())
            if any(e.get("source") == source for e in entries)
        },
        "discovery_exceptions": [e for e in data.get("discovery_exceptions", []) if e.get("source") == source],
    }


def source_digest(data: dict, source: str) -> str:
    snapshot = source_inventory(data, source)
    for group in [*snapshot["categories"].values(), snapshot["discovery_exceptions"]]:
        group.sort(key=lambda entry: json.dumps(entry, sort_keys=True))
    return digest(json.dumps(snapshot, sort_keys=True, ensure_ascii=False))


def valid_source(source) -> bool:
    return (
        isinstance(source, str)
        and bool(source)
        and str(PurePosixPath(source)) == source
        and not source.startswith("/")
        and ".." not in PurePosixPath(source).parts
        and "\\" not in source
        and not any(ord(c) < 32 for c in source)
    )


def read_tree(root: Path, revision: str | None, path: str) -> str:
    if revision is None:
        file = root / path
        if file.is_symlink() or file.stat().st_mode & 0o111:
            raise FragmentError(f"{path}: inputs must be non-executable regular files")
        return file.read_text(encoding="utf-8")
    result = subprocess.run(
        ["git", "show", f"{revision}:{path}"], cwd=root, capture_output=True, text=True, timeout=30,
    )
    if result.returncode:
        raise FragmentError(f"cannot read {path} at {revision}")
    return result.stdout


def fragment_paths(root: Path, directory: str, revision: str | None = None) -> list[str]:
    """List fragment paths in the working tree or a named Git revision."""
    if revision is not None:
        return sorted(tree_fragment_blobs(root, directory, revision))
    extension = ".md" if directory == CASE_DIR else ".json"
    folder = root / directory
    if folder.is_symlink():
        raise FragmentError(f"{directory}: symlink inputs are not allowed")
    return sorted(str(p.relative_to(root)) for p in folder.rglob(f"*{extension}") if p.is_file() or p.is_symlink())


def tree_fragment_blobs(root: Path, directory: str, revision: str) -> dict[str, bytes]:
    """Map historical fragment paths to their exact regular-file blob IDs."""
    extension = ".md" if directory == CASE_DIR else ".json"
    result = subprocess.run(
        ["git", "ls-tree", "-rz", "--full-tree", revision, "--", directory],
        cwd=root, capture_output=True, timeout=30,
    )
    if result.returncode:
        raise FragmentError(f"cannot read fragment tree at {revision}")
    blobs = {}
    for record in result.stdout.split(b"\0"):
        if not record:
            continue
        metadata, raw_path = record.split(b"\t", 1)
        path = raw_path.decode("utf-8")
        if not path.endswith(extension):
            continue
        mode, _, object_id = metadata.split()
        if mode != b"100644":
            raise FragmentError("fragment must be a non-executable regular file")
        blobs[path] = object_id
    return blobs


def parse_case_fragment(path: str, fragment: str) -> tuple[str, str, str]:
    """Read identities without imposing the current guide's section rules."""
    test_id = Path(path).stem
    lines = fragment.strip().splitlines()
    if path != f"{CASE_DIR}/{test_id}.md" or not ID_RE.fullmatch(test_id):
        raise FragmentError(f"{path}: expected a permanent-ID .md filename")
    if len(lines) < 3 or lines[1] or not (header := HEADER_RE.fullmatch(lines[0])):
        raise FragmentError(f"{path}: expected legacy hash, blank line and one unchecked scenario")
    parts = [lines[2]]
    for line in lines[3:]:
        if not re.fullmatch(r" {4}\S.*", line) or re.match(r"(?:[-+*]|\d+[.)])\s", line[4:]):
            raise FragmentError(f"{path}: expected scenario text indented by four spaces")
        parts.append(line[4:])
    definition = " ".join(parts)
    match = DEFINITION_RE.fullmatch(definition)
    if not match or match["id"] != test_id or match[1] != "1":
        raise FragmentError(f"{path}: expected exactly one matching unchecked scenario with ordinal 1")
    return test_id, header[1], definition


def historical_definitions(root: Path, revision: str) -> dict[str, str]:
    """Keep readable historical IDs even when a repair changes guide rules."""
    text = read_tree(root, revision, GUIDE_PATH)
    result = {
        match["id"]: canonical_definition(line)
        for line in text.splitlines() if (match := HISTORICAL_DEFINITION_RE.match(line))
    }
    for path, fragment in historical_case_fragments(root, revision):
        test_id, _, line = parse_case_fragment(path, fragment)
        result[test_id] = line
    return result


def historical_case_fragments(root: Path, revision: str):
    """Read the case blobs in bounded batches from their exact Git revision."""
    blobs = tree_fragment_blobs(root, CASE_DIR, revision)
    paths = sorted(blobs)
    batch_size = 128
    for start in range(0, len(paths), batch_size):
        batch = paths[start:start + batch_size]
        try:
            yield from read_case_blob_batch(root, revision, blobs, batch)
        except subprocess.TimeoutExpired:
            # A partial clone may fetch each missing blob separately. Retain the
            # original per-file timeout when those fetches exhaust the batch budget.
            for path in batch:
                yield from read_case_blob_batch(root, revision, blobs, [path])


def read_case_blob_batch(root: Path, revision: str, blobs: dict[str, bytes], paths: list[str]):
    """Read exact blobs and reject incomplete or unexpected Git output."""
    requests = b"".join(blobs[path] + b"\n" for path in paths)
    result = subprocess.run(
        ["git", "cat-file", "--batch"], cwd=root,
        input=requests, capture_output=True, timeout=30,
    )
    if result.returncode:
        raise FragmentError(f"cannot read case fragments at {revision}")

    output = io.BytesIO(result.stdout)
    for path in paths:
        header = re.fullmatch(rb"([0-9a-f]+) blob (\d+)\n", output.readline())
        if header is None or header[1] != blobs[path]:
            raise FragmentError(f"cannot read {path} at {revision}")
        size = int(header[2])
        blob = output.read(size)
        if len(blob) != size or output.read(1) != b"\n":
            raise FragmentError(f"incomplete read of {path} at {revision}")
        fragment = blob.decode("utf-8")
        yield path, fragment.replace("\r\n", "\n").replace("\r", "\n")
    if output.read(1):
        raise FragmentError(f"unexpected case fragment output at {revision}")


def assemble_guide(text: str, fragments: dict[str, str], *, check_legacy_hash: bool = True) -> str:
    legacy = definitions(text)
    prefix_sections = {}
    section = None
    for line in text.splitlines():
        if line.startswith("#"):
            section = line if line.startswith("### ") else None
        if match := DEFINITION_RE.fullmatch(line):
            prefix_sections.setdefault(match["id"].split("-", 1)[0], set()).add(section)
    replacements = {}
    for path, fragment in sorted(fragments.items()):
        test_id, hash_value, line = parse_case_fragment(path, fragment)
        expected = digest(legacy[test_id]) if test_id in legacy else "none"
        if check_legacy_hash and hash_value != expected:
            raise FragmentError(f"{path}: legacy definition changed; reconcile the fragment")
        if test_id in re.findall(r"^\| ([A-Z]{3,4}-\d{3}) \|", text, re.M):
            raise FragmentError(f"{path}: cannot override a retired ID")
        if test_id not in legacy and len(prefix_sections.get(test_id.split("-", 1)[0], set())) > 1:
            raise FragmentError(f"{path}: prefix spans multiple sections; add this new ID to the shared guide in its intended section")
        replacements[test_id] = line

    # Appended cases stay inside their existing registered checklist section.
    lines = text.splitlines()
    remaining = dict(replacements)
    result = []
    section_ids = []
    ordinal = 0

    def append_new_cases():
        nonlocal ordinal
        prefixes = {test_id.split("-", 1)[0] for test_id in section_ids}
        for test_id in sorted(set(remaining) - set(legacy)):
            if test_id.split("-", 1)[0] in prefixes:
                ordinal += 1
                result.append(re.sub(r"^1\.", f"{ordinal}.", remaining.pop(test_id)))

    for line in lines:
        if line.startswith("#"):
            append_new_cases()
            section_ids = []
            ordinal = 0
        if match := DEFINITION_RE.fullmatch(line):
            test_id = match["id"]
            section_ids.append(test_id)
            ordinal = int(match[1])
            if test_id in remaining:
                line = re.sub(r"^1\.", f"{ordinal}.", remaining.pop(test_id))
        result.append(line)
    append_new_cases()
    if remaining:
        raise FragmentError(f"no existing checklist section for: {', '.join(sorted(remaining))}")
    return "\n".join(result) + "\n"


def replace_source_entries(entries: list[dict], replacement: list[dict], source: str) -> list[dict]:
    """Keep other sources in place, including interleaved legacy entries."""
    positions = [index for index, entry in enumerate(entries) if entry.get("source") == source]
    remaining = iter(replacement)
    merged = []
    for index, entry in enumerate(entries):
        if entry.get("source") != source:
            merged.append(entry)
            continue
        next_entry = next(remaining, None)
        if next_entry is not None:
            merged.append(next_entry)
        if index == positions[-1]:
            merged.extend(remaining)
    if not positions:
        merged.extend(remaining)
    return merged


def assemble_inventory(data: dict, fragments: dict[str, str], *, check_legacy_hash: bool = True) -> dict:
    # Copy only after validating raw entries: an overlay must not erase duplicates.
    result = json.loads(json.dumps(data))
    for path, text in sorted(fragments.items()):
        fragment = decode_inventory(text)
        source = fragment.get("source")
        if not valid_source(source) or path != f"{SURFACE_DIR}/{source}.json":
            raise FragmentError(f"{path}: source must match its canonical fragment filename")
        if set(fragment) - {"source", "legacy_sha256", "categories", "discovery_exceptions"}:
            raise FragmentError(f"{path}: unknown fragment fields")
        if check_legacy_hash and fragment.get("legacy_sha256") != source_digest(data, source):
            raise FragmentError(f"{path}: legacy source mapping changed; reconcile the fragment")
        if not isinstance(fragment.get("legacy_sha256"), str) or not re.fullmatch(r"[0-9a-f]{64}", fragment["legacy_sha256"]):
            raise FragmentError(f"{path}: invalid legacy source hash")
        entries = [e for group in fragment["categories"].values() for e in group]
        entries += fragment.get("discovery_exceptions", [])
        if any(e.get("source") != source for e in entries):
            raise FragmentError(f"{path}: every entry must belong to {source}")
        for category in sorted(set(result["categories"]) | set(fragment["categories"])):
            result["categories"][category] = replace_source_entries(
                result["categories"].get(category, []), fragment["categories"].get(category, []), source,
            )
        if "discovery_exceptions" in result or fragment.get("discovery_exceptions"):
            result["discovery_exceptions"] = replace_source_entries(
                result.get("discovery_exceptions", []), fragment.get("discovery_exceptions", []), source,
            )
    return result


def load_guide(
    root: Path, guide_path: str = GUIDE_PATH, revision: str | None = None, *, check_legacy_hash: bool = True,
) -> str:
    paths = fragment_paths(root, CASE_DIR, revision)
    return assemble_guide(
        read_tree(root, revision, guide_path), {p: read_tree(root, revision, p) for p in paths},
        check_legacy_hash=check_legacy_hash,
    )


def load_inventory(
    root: Path, inventory_path: str = INVENTORY_PATH, revision: str | None = None, *, check_legacy_hash: bool = True,
) -> dict:
    paths = fragment_paths(root, SURFACE_DIR, revision)
    data = decode_inventory(read_tree(root, revision, inventory_path))
    return assemble_inventory(data, {p: read_tree(root, revision, p) for p in paths}, check_legacy_hash=check_legacy_hash)


def write_new(root: Path, path: str, text: str) -> None:
    destination = root / path
    if any(p.is_symlink() for p in [destination, *destination.parents]):
        raise FragmentError("extraction cannot write through a symlink")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with destination.open("x", encoding="utf-8") as handle:
        handle.write(text)


def extract_case(root: Path, test_id: str) -> None:
    if not ID_RE.fullmatch(test_id):
        raise FragmentError("invalid permanent test ID")
    legacy = definitions(read_tree(root, None, GUIDE_PATH))
    effective = definitions(load_guide(root))
    if test_id not in effective:
        raise FragmentError(f"unknown test ID: {test_id}")
    hash_value = digest(legacy[test_id]) if test_id in legacy else "none"
    write_new(root, f"{CASE_DIR}/{test_id}.md", f"<!-- legacy-sha256: {hash_value} -->\n\n{effective[test_id]}\n")


def extract_source(root: Path, source: str) -> None:
    if not valid_source(source):
        raise FragmentError("invalid source path")
    legacy = decode_inventory(read_tree(root, None, INVENTORY_PATH))
    effective = source_inventory(load_inventory(root), source)
    if not (root / source).is_file():
        raise FragmentError(f"source does not exist: {source}")
    fragment = {"source": source, "legacy_sha256": source_digest(legacy, source), **effective}
    write_new(root, f"{SURFACE_DIR}/{source}.json", json.dumps(fragment, indent=2, ensure_ascii=False) + "\n")
