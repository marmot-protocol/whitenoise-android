#!/usr/bin/env python3
"""Download, validate, and atomically prepare the pinned MarmotKit Android bundle."""

from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import mmap
import os
import re
import shutil
import struct
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from contextlib import contextmanager
from pathlib import Path, PurePosixPath

try:
    import fcntl
except ImportError:  # Windows
    fcntl = None
    import msvcrt


KOTLIN_FILES = (
    "kotlin/dev/ipf/marmotkit/marmot_uniffi.kt",
    "kotlin/dev/ipf/marmotkit/MarmotAndroid.kt",
    "kotlin/io/crates/keyring/Keyring.kt",
)
ABI_MACHINES = {
    "arm64-v8a": (2, 183),
    "armeabi-v7a": (1, 40),
    "x86": (1, 3),
    "x86_64": (2, 62),
}
JNI_FILES = tuple(f"jniLibs/{abi}/libmarmot_uniffi.so" for abi in ABI_MACHINES)
ELF_METADATA_FILE = "android-elf.json"
REQUIRED_ELF_EXPORTS = (
    b"uniffi_marmot_uniffi_fn_constructor_marmot_new",
    b"Java_io_crates_keyring_Keyring_00024Companion_initializeNdkContext",
)
PAYLOAD_FILES = (*KOTLIN_FILES, *JNI_FILES, ELF_METADATA_FILE, "manifest.json")
PREPARED_METADATA_FILES = {
    ".prepared.json",
    "marmotkit-api-signature.txt",
    "prepared-files.sha256",
    "native-provenance.json",
}
MANIFEST_CONTENTS = (KOTLIN_FILES[0], *JNI_FILES)
REQUIRED_PROPERTIES = {
    "schema",
    "source",
    "mdk-sha",
    "mdk-short-sha",
    "features",
    "artifact-id",
    "artifact-tag",
    "artifact-url",
    "artifact-sha256",
    "archive-root",
    "manifest-schema",
    "workspace-version",
    "android-api",
    "api-type-count",
    "api-checksum-count",
    "api-helper-declaration-count",
}
MAX_FILE_BYTES = 200 * 1024 * 1024
MAX_ARCHIVE_UNCOMPRESSED_BYTES = 600 * 1024 * 1024
MAX_ARCHIVE_DOWNLOAD_BYTES = 256 * 1024 * 1024
DOWNLOAD_ATTEMPTS = 3
DOWNLOAD_RETRY_DELAYS_SECONDS = (1, 2)


class PreparationError(RuntimeError):
    """The pinned artifact failed a fail-closed preparation check."""


class HttpsOnlyRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Allow artifact redirects only when the resolved destination stays on HTTPS."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        redirected = super().redirect_request(req, fp, code, msg, headers, newurl)
        if redirected is not None and urllib.parse.urlsplit(redirected.full_url).scheme != "https":
            raise PreparationError(f"artifact redirect must use HTTPS: {redirected.full_url}")
        return redirected


def parse_properties(path: Path) -> dict[str, str]:
    """Read and validate a MarmotKit lock from disk."""
    return parse_lock_text(path.read_text(encoding="utf-8"), path)


def parse_lock_text(text: str, path: Path) -> dict[str, str]:
    """Validate the exact lock snapshot supplied by the caller."""
    properties: dict[str, str] = {}
    for line_number, raw_line in enumerate(text.splitlines(), 1):
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.partition("=")
        if not separator or not key.strip() or not value.strip():
            raise PreparationError(f"invalid lock entry at {path}:{line_number}")
        key = key.strip()
        if key in properties:
            raise PreparationError(f"duplicate lock property: {key}")
        properties[key] = value.strip()
    missing = sorted(REQUIRED_PROPERTIES - properties.keys())
    if missing:
        raise PreparationError(f"missing lock properties: {', '.join(missing)}")
    if properties["schema"] != "1":
        raise PreparationError(f"unsupported lock schema: {properties['schema']}")
    sha = properties["artifact-sha256"]
    source_sha = properties["mdk-sha"]
    if len(sha) != 64 or any(character not in "0123456789abcdef" for character in sha):
        raise PreparationError("artifact-sha256 must be a lowercase SHA-256")
    if len(source_sha) != 40 or any(character not in "0123456789abcdef" for character in source_sha):
        raise PreparationError("mdk-sha must be a lowercase full Git SHA")
    if properties["mdk-short-sha"] != source_sha[:8]:
        raise PreparationError("mdk-short-sha does not match mdk-sha")
    artifact_url = urllib.parse.urlsplit(properties["artifact-url"])
    if artifact_url.scheme != "https" or not artifact_url.netloc:
        raise PreparationError("artifact-url must be an absolute HTTPS URL")
    for key in ("api-type-count", "api-checksum-count", "api-helper-declaration-count"):
        if not properties[key].isdigit() or int(properties[key]) <= 0:
            raise PreparationError(f"{key} must be a positive integer")
    root = PurePosixPath(properties["archive-root"])
    if root.is_absolute() or len(root.parts) != 1 or root.name in {"", ".", ".."}:
        raise PreparationError("archive-root must be one safe directory name")
    return properties


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def download_once(url: str, temporary: Path, opener) -> None:
    request = urllib.request.Request(url, headers={"User-Agent": "whitenoise-android-marmotkit/1"})
    # Unauthenticated GitHub API calls share a 60/hour limit per address, which hosted runners exhaust.
    # The workflow token is sent to the API host only, and never follows a redirect elsewhere.
    token = os.environ.get("GITHUB_TOKEN")
    target = urllib.parse.urlsplit(url)
    if token and target.scheme == "https" and target.hostname == "api.github.com":
        request.add_unredirected_header("Authorization", f"Bearer {token}")
    with temporary.open("wb") as output, opener.open(request, timeout=60) as response:
        if response.status != 200:
            raise PreparationError(f"artifact download returned HTTP {response.status}")
        final_url = response.geturl()
        if urllib.parse.urlsplit(final_url).scheme != "https":
            raise PreparationError(f"artifact download resolved to a non-HTTPS URL: {final_url}")
        content_length = response.headers.get("Content-Length")
        if content_length is not None:
            try:
                declared_size = int(content_length)
            except ValueError as error:
                raise PreparationError("artifact download returned an invalid Content-Length") from error
            if declared_size < 0 or declared_size > MAX_ARCHIVE_DOWNLOAD_BYTES:
                raise PreparationError("artifact download exceeds the compressed size limit")
        downloaded = 0
        while chunk := response.read(1024 * 1024):
            downloaded += len(chunk)
            if downloaded > MAX_ARCHIVE_DOWNLOAD_BYTES:
                raise PreparationError("artifact download exceeds the compressed size limit")
            output.write(chunk)
        output.flush()
        os.fsync(output.fileno())


def retryable_download_error(error: BaseException) -> bool:
    if isinstance(error, urllib.error.HTTPError):
        return error.code in {408, 425, 429} or 500 <= error.code < 600
    return isinstance(
        error,
        (
            urllib.error.URLError,
            TimeoutError,
            ConnectionError,
            http.client.HTTPException,
        ),
    )


def download(url: str, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary_name = tempfile.mkstemp(prefix=f".{destination.name}.", suffix=".part", dir=destination.parent)
    os.close(descriptor)
    temporary = Path(temporary_name)
    opener = urllib.request.build_opener(HttpsOnlyRedirectHandler())
    try:
        for attempt in range(1, DOWNLOAD_ATTEMPTS + 1):
            try:
                download_once(url, temporary, opener)
                break
            except Exception as error:
                if attempt == DOWNLOAD_ATTEMPTS or not retryable_download_error(error):
                    raise
                delay = DOWNLOAD_RETRY_DELAYS_SECONDS[attempt - 1]
                print(
                    f"warning: MarmotKit artifact download attempt {attempt}/{DOWNLOAD_ATTEMPTS} failed; "
                    f"retrying in {delay}s: {error}",
                    file=sys.stderr,
                )
                time.sleep(delay)
        os.replace(temporary, destination)
    except Exception:
        temporary.unlink(missing_ok=True)
        raise


def copy_atomically(source: Path, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary_name = tempfile.mkstemp(prefix=f".{destination.name}.", suffix=".part", dir=destination.parent)
    temporary = Path(temporary_name)
    try:
        with source.open("rb") as input_file, os.fdopen(descriptor, "wb") as output:
            shutil.copyfileobj(input_file, output, length=1024 * 1024)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, destination)
    except Exception:
        temporary.unlink(missing_ok=True)
        raise


def ensure_archive(
    properties: dict[str, str],
    cache_root: Path,
    supplied_artifact: Path | None,
    offline: bool,
) -> Path:
    expected_sha = properties["artifact-sha256"]
    archive = cache_root / "downloads" / f"{expected_sha}.zip"
    if supplied_artifact is not None:
        if not supplied_artifact.is_file():
            raise PreparationError(f"artifact does not exist: {supplied_artifact}")
        actual_sha = sha256(supplied_artifact)
        if actual_sha != expected_sha:
            raise PreparationError(f"artifact checksum mismatch: expected {expected_sha}, got {actual_sha}")
        if not archive.is_file() or sha256(archive) != expected_sha:
            copy_atomically(supplied_artifact, archive)
    elif not archive.is_file() or sha256(archive) != expected_sha:
        if archive.exists():
            archive.unlink()
        if offline:
            raise PreparationError(f"pinned artifact is not cached for offline use: {archive}")
        download(properties["artifact-url"], archive)
    if not archive.is_file():
        raise PreparationError(f"artifact does not exist: {archive}")
    actual_sha = sha256(archive)
    if actual_sha != expected_sha:
        raise PreparationError(f"artifact checksum mismatch: expected {expected_sha}, got {actual_sha}")
    return archive


def safe_archive_files(archive: zipfile.ZipFile, root: str) -> dict[str, zipfile.ZipInfo]:
    entries: dict[str, zipfile.ZipInfo] = {}
    total_size = 0
    prefix = f"{root}/"
    for info in archive.infolist():
        name = info.filename
        path = PurePosixPath(name)
        if "\\" in name or path.is_absolute() or ".." in path.parts or not name.startswith(prefix):
            raise PreparationError(f"unsafe archive entry: {name}")
        if info.is_dir():
            continue
        relative = name[len(prefix) :]
        if relative in entries:
            raise PreparationError(f"duplicate archive entry: {relative}")
        if relative not in PAYLOAD_FILES:
            raise PreparationError(f"unexpected archive entry: {relative}")
        if (info.external_attr >> 16) & 0o170000 == 0o120000:
            raise PreparationError(f"symbolic links are not allowed: {relative}")
        if info.file_size > MAX_FILE_BYTES:
            raise PreparationError(f"archive entry is too large: {relative}")
        total_size += info.file_size
        entries[relative] = info
    missing = sorted(set(PAYLOAD_FILES) - entries.keys())
    if missing:
        raise PreparationError(f"missing archive entries: {', '.join(missing)}")
    if total_size > MAX_ARCHIVE_UNCOMPRESSED_BYTES:
        raise PreparationError("artifact exceeds the uncompressed size limit")
    return entries


def read_json_object(data: bytes, name: str) -> dict:
    """Read a JSON object with exactly one value for each key."""
    def reject_duplicate_keys(pairs: list[tuple[str, object]]) -> dict[str, object]:
        result: dict[str, object] = {}
        for key, value in pairs:
            if key in result:
                raise PreparationError(f"duplicate {name} key: {key}")
            result[key] = value
        return result

    try:
        value = json.loads(data, object_pairs_hook=reject_duplicate_keys)
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise PreparationError(f"malformed {name}: {error}") from error
    if not isinstance(value, dict):
        raise PreparationError(f"{name} must be an object")
    return value


def read_manifest(archive: zipfile.ZipFile, entry: zipfile.ZipInfo) -> dict:
    """Read the Android artifact manifest from its validated ZIP entry."""
    return read_json_object(archive.read(entry), "artifact manifest")


def validate_manifest(archive: zipfile.ZipFile, entry: zipfile.ZipInfo, properties: dict[str, str]) -> None:
    """Match the archive's manifest with the lock and Android bundle layout."""
    if properties["manifest-schema"] != "mdk-android-v1":
        raise PreparationError(f"unsupported artifact manifest schema: {properties['manifest-schema']}")
    manifest = read_manifest(archive, entry)
    expected = {
        "name": "marmotkit-android",
        "version": properties["artifact-id"],
        "tag": properties["artifact-tag"],
        "source_sha": properties["mdk-sha"],
        "workspace_version": properties["workspace-version"],
        "android_api": properties["android-api"],
    }
    for key, value in expected.items():
        if str(manifest.get(key)) != value:
            raise PreparationError(f"manifest {key} mismatch: expected {value}, got {manifest.get(key)!r}")
    if manifest.get("contents") != list(MANIFEST_CONTENTS):
        raise PreparationError("manifest contents do not match the pinned Android contract")
    if manifest.get("elf_validation") != ELF_METADATA_FILE:
        raise PreparationError(f"manifest elf_validation must name {ELF_METADATA_FILE}")
    cargo_lock = manifest.get("cargo_lock_sha256", "")
    if not isinstance(cargo_lock, str) or not re.fullmatch(r"[0-9a-f]{64}", cargo_lock):
        raise PreparationError("manifest cargo_lock_sha256 is invalid")
    for key in ("rustc", "cargo", "android_ndk_home"):
        if not isinstance(manifest.get(key), str) or not manifest[key].strip():
            raise PreparationError(f"manifest {key} is missing")


def validate_elf(path: Path, abi: str) -> tuple[int, ...]:
    """Validate one JNI library and return its declared PT_LOAD alignments."""
    expected_class, expected_machine = ABI_MACHINES[abi]
    with path.open("rb") as library:
        if os.fstat(library.fileno()).st_size < 20:
            raise PreparationError(f"{abi} library is not a little-endian ELF")
        image = mmap.mmap(library.fileno(), 0, access=mmap.ACCESS_READ)
    with image:
        if len(image) < 20 or image[:4] != b"\x7fELF" or image[5] != 1:
            raise PreparationError(f"{abi} library is not a little-endian ELF")
        if image[4] != expected_class or struct.unpack_from("<H", image, 18)[0] != expected_machine:
            raise PreparationError(f"{abi} library has the wrong ELF architecture")

        if expected_class == 1:
            header_format = "<16sHHIIIIIHHHHHH"
            program_format = "<IIIIIIII"
            program_alignment_index = 7
            section_format = "<IIIIIIIIII"
            symbol_format = "<IIIBBH"
            symbol_info_index = 3
            symbol_other_index = 4
            symbol_section_index = 5
        else:
            header_format = "<16sHHIQQQIHHHHHH"
            program_format = "<IIQQQQQQ"
            program_alignment_index = 7
            section_format = "<IIQQQQIIQQ"
            symbol_format = "<IBBHQQ"
            symbol_info_index = 1
            symbol_other_index = 2
            symbol_section_index = 3

        header_size = struct.calcsize(header_format)
        if len(image) < header_size:
            raise PreparationError(f"{abi} library has a truncated ELF header")
        header = struct.unpack_from(header_format, image)
        elf_type = header[1]
        program_offset = header[5]
        program_entry_size = header[9]
        program_count = header[10]
        section_offset = header[6]
        section_entry_size = header[11]
        section_count = header[12]
        section_struct_size = struct.calcsize(section_format)
        if elf_type != 3:
            raise PreparationError(f"{abi} library is not an ELF shared object")
        program_struct_size = struct.calcsize(program_format)
        if program_offset == 0 or program_entry_size < program_struct_size or program_count <= 0:
            raise PreparationError(f"{abi} library has no readable ELF program table")
        if program_offset + program_count * program_entry_size > len(image):
            raise PreparationError(f"{abi} library has a truncated ELF program table")
        load_alignments = []
        for index in range(program_count):
            offset = program_offset + index * program_entry_size
            program = struct.unpack_from(program_format, image, offset)
            if program[0] == 1:
                load_alignments.append(program[program_alignment_index])
        if not load_alignments:
            raise PreparationError(f"{abi} library has no loadable ELF segments")
        if any(alignment <= 0 or alignment & (alignment - 1) for alignment in load_alignments):
            raise PreparationError(f"{abi} library has an invalid ELF load alignment")
        if section_offset == 0 or section_entry_size < section_struct_size:
            raise PreparationError(f"{abi} library has no readable ELF section table")

        def section(index: int) -> tuple[int, ...]:
            offset = section_offset + index * section_entry_size
            if offset < section_offset or offset + section_struct_size > len(image):
                raise PreparationError(f"{abi} library has a truncated ELF section table")
            return struct.unpack_from(section_format, image, offset)

        if section_count == 0:
            section_count = section(0)[5]
        if section_count <= 0 or section_offset + section_count * section_entry_size > len(image):
            raise PreparationError(f"{abi} library has a truncated ELF section table")

        dynamic_symbol_sections = []
        for index in range(section_count):
            entry = section(index)
            if entry[1] == 11:
                dynamic_symbol_sections.append(entry)
        if not dynamic_symbol_sections:
            raise PreparationError(f"{abi} library has no dynamic symbol table")

        found: set[bytes] = set()
        symbol_struct_size = struct.calcsize(symbol_format)
        for symbol_section in dynamic_symbol_sections:
            symbol_offset = symbol_section[4]
            symbol_size = symbol_section[5]
            string_section_index = symbol_section[6]
            symbol_entry_size = symbol_section[9]
            if string_section_index >= section_count or symbol_entry_size < symbol_struct_size:
                raise PreparationError(f"{abi} library has a malformed dynamic symbol table")
            if symbol_size % symbol_entry_size != 0 or symbol_offset + symbol_size > len(image):
                raise PreparationError(f"{abi} library has a truncated dynamic symbol table")

            string_section = section(string_section_index)
            if string_section[1] != 3:
                raise PreparationError(f"{abi} dynamic symbols do not reference a string table")
            string_offset = string_section[4]
            string_size = string_section[5]
            if string_offset + string_size > len(image):
                raise PreparationError(f"{abi} library has a truncated dynamic string table")

            for entry_offset in range(symbol_offset, symbol_offset + symbol_size, symbol_entry_size):
                symbol = struct.unpack_from(symbol_format, image, entry_offset)
                name_offset = symbol[0]
                binding = symbol[symbol_info_index] >> 4
                visibility = symbol[symbol_other_index] & 0x03
                defined_section = symbol[symbol_section_index]
                if binding not in {1, 2} or visibility not in {0, 3} or defined_section == 0:
                    continue
                if name_offset >= string_size:
                    raise PreparationError(f"{abi} dynamic symbol has an invalid name offset")
                name_start = string_offset + name_offset
                name_end = image.find(b"\0", name_start, string_offset + string_size)
                if name_end < 0:
                    raise PreparationError(f"{abi} dynamic symbol has an unterminated name")
                name = image[name_start:name_end]
                if name in REQUIRED_ELF_EXPORTS:
                    found.add(name)

    for symbol in REQUIRED_ELF_EXPORTS:
        if symbol not in found:
            raise PreparationError(f"{abi} library is missing expected export {symbol.decode()}")
    return tuple(load_alignments)


def validate_elf_metadata(prepared_root: Path) -> None:
    """Cross-check the bundle's Android ABI metadata against every JNI library."""

    def reject_duplicate_keys(pairs: list[tuple[str, object]]) -> dict[str, object]:
        result: dict[str, object] = {}
        for key, value in pairs:
            if key in result:
                raise PreparationError(f"duplicate {ELF_METADATA_FILE} key: {key}")
            result[key] = value
        return result

    metadata_path = prepared_root / ELF_METADATA_FILE
    try:
        metadata = json.loads(metadata_path.read_text(encoding="utf-8"), object_pairs_hook=reject_duplicate_keys)
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise PreparationError(f"malformed {ELF_METADATA_FILE}: {error}") from error
    expected_top_level = {"schema_version", "minimum_64bit_load_alignment", "libraries"}
    if not isinstance(metadata, dict) or set(metadata) != expected_top_level:
        raise PreparationError(f"{ELF_METADATA_FILE} has an unexpected schema")
    if type(metadata["schema_version"]) is not int or metadata["schema_version"] != 1:
        raise PreparationError(f"{ELF_METADATA_FILE} has an unsupported schema version")
    minimum_alignment = metadata["minimum_64bit_load_alignment"]
    if (
        type(minimum_alignment) is not int
        or minimum_alignment < 16 * 1024
        or minimum_alignment & (minimum_alignment - 1)
    ):
        raise PreparationError(f"{ELF_METADATA_FILE} has an invalid 64-bit load alignment policy")
    libraries = metadata["libraries"]
    if not isinstance(libraries, dict) or set(libraries) != set(JNI_FILES):
        raise PreparationError(f"{ELF_METADATA_FILE} libraries do not match the Android ABI contract")

    expected_record_keys = {"abi", "elf_class", "load_alignments", "machine", "sha256"}
    for abi, (elf_class, machine) in ABI_MACHINES.items():
        relative = f"jniLibs/{abi}/libmarmot_uniffi.so"
        record = libraries[relative]
        if not isinstance(record, dict) or set(record) != expected_record_keys:
            raise PreparationError(f"{ELF_METADATA_FILE} entry for {abi} has an unexpected schema")
        expected_bits = 32 if elf_class == 1 else 64
        if record["abi"] != abi or record["elf_class"] != expected_bits or record["machine"] != machine:
            raise PreparationError(f"{ELF_METADATA_FILE} entry for {abi} has mismatched architecture data")
        path = prepared_root / relative
        if record["sha256"] != sha256(path):
            raise PreparationError(f"{ELF_METADATA_FILE} entry for {abi} has a mismatched library checksum")
        actual_alignments = validate_elf(path, abi)
        reported_alignments = record["load_alignments"]
        if (
            not isinstance(reported_alignments, list)
            or any(type(alignment) is not int for alignment in reported_alignments)
            or tuple(reported_alignments) != actual_alignments
        ):
            raise PreparationError(f"{ELF_METADATA_FILE} entry for {abi} has mismatched load alignments")
        if elf_class == 2 and any(alignment < minimum_alignment for alignment in actual_alignments):
            raise PreparationError(f"{abi} library does not satisfy the 64-bit load alignment policy")


def helper_api_declarations(prepared_root: Path) -> list[str]:
    declarations: list[str] = []
    for relative in KOTLIN_FILES[1:]:
        source = (prepared_root / relative).read_text(encoding="utf-8")
        for raw_line in source.splitlines():
            line = raw_line.strip()
            match = re.match(
                r"^(?:public\s+)?((?:(?:data|enum|sealed|open|abstract)\s+)?(?:class|interface|object)\s+[A-Za-z0-9_]+)",
                line,
            )
            if match is None and line.startswith("companion object"):
                declarations.append(f"{relative}:companion object")
                continue
            if match is None:
                match = re.match(
                    r"^(?:public\s+)?((?:external\s+)?fun\s+[A-Za-z0-9_]+\s*\([^)]*\))",
                    line,
                )
            if match is not None:
                declarations.append(f"{relative}:{match.group(1)}")
    return sorted(set(declarations))


def read_api_declarations(prepared_root: Path) -> tuple[list[str], list[str], list[str]]:
    """Read the generated Kotlin types, helper declarations, and UniFFI checksums."""
    binding = prepared_root / KOTLIN_FILES[0]
    source = binding.read_text(encoding="utf-8")
    types = sorted(
        {
            f"{kind} {name}"
            for kind, name in re.findall(
                r"^(public interface|open class|data class|enum class|sealed class)\s+([A-Za-z0-9_]+)",
                source,
                re.MULTILINE,
            )
            if name not in {"FfiConverter"}
        },
    )
    helpers = helper_api_declarations(prepared_root)
    checksums = sorted(
        {
            f"{name}={value}"
            for name, value in re.findall(
                r"if \(lib\.(uniffi_marmot_uniffi_checksum_[A-Za-z0-9_]+)\(\) != ([0-9]+)\.toShort\(\)\)",
                source,
            )
        },
    )
    if not types or not checksums:
        raise PreparationError("generated Kotlin has no inspectable public API signature")
    return types, helpers, checksums


def api_signature(prepared_root: Path, properties: dict[str, str]) -> str:
    """Render the API signature after checking the declaration counts in the lock."""
    types, helpers, checksums = read_api_declarations(prepared_root)
    expected_type_count = int(properties["api-type-count"])
    expected_checksum_count = int(properties["api-checksum-count"])
    expected_helper_count = int(properties["api-helper-declaration-count"])
    if (
        len(types) != expected_type_count
        or len(checksums) != expected_checksum_count
        or len(helpers) != expected_helper_count
    ):
        raise PreparationError(
            "generated Kotlin API signature count mismatch: "
            f"expected {expected_type_count} types/{expected_checksum_count} checksums/"
            f"{expected_helper_count} helper declarations, "
            f"got {len(types)} types/{len(checksums)} checksums/{len(helpers)} helper declarations",
        )
    kotlin_hashes = tuple(f"{relative}={sha256(prepared_root / relative)}" for relative in KOTLIN_FILES)
    return "\n".join(
        (
            "# Generated MarmotKit Android API signature",
            f"artifact-id={properties['artifact-id']}",
            f"source-sha={properties['mdk-sha']}",
            f"artifact-sha256={properties['artifact-sha256']}",
            "",
            "[kotlin-files]",
            *kotlin_hashes,
            "",
            "[types]",
            *types,
            "",
            "[helper-public-api]",
            *helpers,
            "",
            "[uniffi-api-checksums]",
            *checksums,
            "",
        ),
    )


def write_api_signature(prepared_root: Path, destination: Path, properties: dict[str, str]) -> None:
    destination.write_text(api_signature(prepared_root, properties), encoding="utf-8")


def archive_payload_hashes(archive_path: Path, properties: dict[str, str]) -> dict[str, str]:
    with zipfile.ZipFile(archive_path) as archive:
        entries = safe_archive_files(archive, properties["archive-root"])
        validate_manifest(archive, entries["manifest.json"], properties)
        hashes: dict[str, str] = {}
        for relative, info in entries.items():
            digest = hashlib.sha256()
            with archive.open(info) as source:
                for chunk in iter(lambda: source.read(1024 * 1024), b""):
                    digest.update(chunk)
            hashes[relative] = digest.hexdigest()
        return hashes


def validate_prepared(output: Path, properties: dict[str, str], archive_hashes: dict[str, str]) -> bool:
    marker = output / ".prepared.json"
    try:
        metadata = json.loads(marker.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return False
    if metadata.get("artifact_sha256") != properties["artifact-sha256"]:
        return False
    api_signature_path = output / "marmotkit-api-signature.txt"
    if not api_signature_path.is_file() or sha256(api_signature_path) != metadata.get("api_signature_sha256"):
        return False
    marker_files = metadata.get("files")
    if marker_files != archive_hashes:
        return False
    # Gradle compiles every file under the prepared tree and follows links, so a cached tree with
    # extra files or any symlink is rebuilt.
    entries = list(output.rglob("*"))
    if output.is_symlink() or any(path.is_symlink() for path in entries):
        return False
    present = {path.relative_to(output).as_posix() for path in entries if not path.is_dir()}
    if not present <= set(archive_hashes) | PREPARED_METADATA_FILES:
        return False
    try:
        for relative, expected_sha in archive_hashes.items():
            path = output / relative
            if not path.is_file() or sha256(path) != expected_sha:
                return False
        validate_elf_metadata(output)
        if api_signature(output, properties) != api_signature_path.read_text(encoding="utf-8"):
            return False
    except PreparationError:
        return False
    return True


def extract_atomically(archive_path: Path, output: Path, properties: dict[str, str]) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = Path(tempfile.mkdtemp(prefix=f".{output.name}.", dir=output.parent))
    try:
        with zipfile.ZipFile(archive_path) as archive:
            entries = safe_archive_files(archive, properties["archive-root"])
            validate_manifest(archive, entries["manifest.json"], properties)
            for relative, info in entries.items():
                destination = temporary / relative
                destination.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(info) as source, destination.open("wb") as target:
                    shutil.copyfileobj(source, target, length=1024 * 1024)
        validate_elf_metadata(temporary)
        write_api_signature(
            temporary,
            temporary / "marmotkit-api-signature.txt",
            properties,
        )
        api_signature_sha = sha256(temporary / "marmotkit-api-signature.txt")
        signatures = []
        file_hashes = {}
        for relative in PAYLOAD_FILES:
            path = temporary / relative
            file_hash = sha256(path)
            file_hashes[relative] = file_hash
            signatures.append(f"{file_hash}  {path.stat().st_size:>12}  {relative}")
        (temporary / "prepared-files.sha256").write_text("\n".join(signatures) + "\n", encoding="utf-8")
        (temporary / ".prepared.json").write_text(
            json.dumps(
                {
                    "schema": 1,
                    "artifact_id": properties["artifact-id"],
                    "artifact_sha256": properties["artifact-sha256"],
                    "api_signature_sha256": api_signature_sha,
                    "files": file_hashes,
                    "source_sha": properties["mdk-sha"],
                },
                sort_keys=True,
            )
            + "\n",
            encoding="utf-8",
        )
        if output.is_symlink():
            output.unlink()
        elif output.exists():
            shutil.rmtree(output)
        os.replace(temporary, output)
    finally:
        if temporary.exists():
            shutil.rmtree(temporary)


@contextmanager
def preparation_lock(cache_root: Path, artifact_sha: str):
    lock_path = cache_root / "locks" / f"{artifact_sha}.lock"
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    with lock_path.open("a+b") as lock_file:
        if fcntl is not None:
            fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)
        else:
            lock_file.seek(0, os.SEEK_END)
            if lock_file.tell() == 0:
                lock_file.write(b"\0")
                lock_file.flush()
            lock_file.seek(0)
            msvcrt.locking(lock_file.fileno(), msvcrt.LK_LOCK, 1)
            try:
                yield
            finally:
                lock_file.seek(0)
                msvcrt.locking(lock_file.fileno(), msvcrt.LK_UNLCK, 1)


ABI_TARGETS = {"arm64-v8a": "aarch64-linux-android", "armeabi-v7a": "armv7-linux-androideabi",
               "x86": "i686-linux-android", "x86_64": "x86_64-linux-android"}


def native_features(manifest: dict, properties: dict[str, str]) -> dict:
    """Compare a declared upstream feature set with the independently pinned Android selection."""
    selected = sorted(properties["features"].split(","))
    upstream = manifest.get("features")
    if "features" not in manifest:
        return {"android_lock": selected, "upstream_manifest": None, "status": "unverified"}
    if (not isinstance(upstream, list) or not upstream or
            any(not isinstance(feature, str) or not re.fullmatch(r"[A-Za-z0-9_-]+", feature) for feature in upstream) or
            len(upstream) != len(set(upstream))):
        raise PreparationError("manifest features must be a unique explicit feature list")
    if sorted(upstream) != selected:
        raise PreparationError("manifest features differ from the Android MarmotKit lock")
    return {"android_lock": selected, "upstream_manifest": sorted(upstream), "status": "matched_manifest"}


def native_provenance(output: Path, properties: dict[str, str], lock_sha256: str) -> dict:
    """Describe verified artifact bytes without pretending Cargo.lock is a link set."""
    manifest_path = output / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    return {
        "schema": 1, "source": properties["source"], "source_sha": properties["mdk-sha"],
        "lock_sha256": lock_sha256, "artifact_id": properties["artifact-id"],
        "artifact_sha256": properties["artifact-sha256"], "manifest_sha256": sha256(manifest_path),
        "features": native_features(manifest, properties),
        "cargo_lock_sha256": manifest["cargo_lock_sha256"],
        "libraries": [{"abi": abi, "target": ABI_TARGETS[abi],
                       "sha256": sha256(output / "jniLibs" / abi / "libmarmot_uniffi.so")}
                      for abi in sorted(ABI_MACHINES)],
        "licenses": {"status": "unverified", "reason": "Published artifact has no target-resolved crate licence inventory."},
        "crate_reachability": {"status": "unverified", "reason": "Workspace Cargo.lock digest is not the Android link set."},
    }


def prepare(args: argparse.Namespace) -> Path:
    """Verify pinned payloads under the cache lock, then refresh inspectable provenance."""
    properties = parse_properties(args.lock)
    output = args.cache_root / properties["artifact-sha256"] / properties["archive-root"]
    with preparation_lock(args.cache_root, properties["artifact-sha256"]):
        archive = ensure_archive(properties, args.cache_root, args.artifact, args.offline)
        trusted_hashes = archive_payload_hashes(archive, properties)
        if not validate_prepared(output, properties, trusted_hashes):
            extract_atomically(archive, output, properties)
            if not validate_prepared(output, properties, trusted_hashes):
                raise PreparationError("prepared artifact failed its final validation")
        provenance = native_provenance(output, properties, sha256(args.lock))
        pending = output / ".native-provenance.tmp"
        # A fresh file: an existing name could share its inode with a verified payload file.
        pending.unlink(missing_ok=True)
        pending.write_text(json.dumps(provenance, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        os.replace(pending, output / "native-provenance.json")
    return output


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--lock", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, required=True)
    parser.add_argument("--artifact", type=Path)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    try:
        output = prepare(args)
    except (PreparationError, OSError, zipfile.BadZipFile) as error:
        print(f"error: MarmotKit artifact preparation failed: {error}", file=sys.stderr)
        return 1
    print(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
