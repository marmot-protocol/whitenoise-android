#!/usr/bin/env python3
"""Hermetic regression tests for MarmotKit artifact preparation."""

from __future__ import annotations

import hashlib
import io
import json
import os
import stat
import struct
import subprocess
import tempfile
import unittest
import warnings
import zipfile
from argparse import Namespace
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock


if __package__:
    from . import prepare_marmotkit_artifact as PREPARE, sync_marmotkit_rc as SYNC
else:
    import prepare_marmotkit_artifact as PREPARE
    import sync_marmotkit_rc as SYNC

SOURCE_SHA = "3fc4eb83974eb64ecb298856b0db70cc3055af57"
ROOT = "marmotkit-android-0.9.12"
RC_META_COMMIT = "c" * 40
RC_META_URL = f"{SYNC.MDK_RAW_URL}/{RC_META_COMMIT}/rc/latest.json"


def fake_elf(
    elf_class: int,
    machine: int,
    *,
    include_exports: bool = True,
    export_binding: int = 1,
    export_section: int = 3,
    trailing_data: bytes = b"",
    load_alignment: int | None = None,
) -> bytes:
    symbols = PREPARE.REQUIRED_ELF_EXPORTS if include_exports else ()
    strings = bytearray(b"\0")
    name_offsets = []
    for symbol in symbols:
        name_offsets.append(len(strings))
        strings.extend(symbol + b"\0")

    if elf_class == 1:
        header_format = "<16sHHIIIIIHHHHHH"
        section_format = "<IIIIIIIIII"
        symbol_format = "<IIIBBH"
    else:
        header_format = "<16sHHIQQQIHHHHHH"
        section_format = "<IIQQQQIIQQ"
        symbol_format = "<IBBHQQ"
    header_size = struct.calcsize(header_format)
    if elf_class == 1:
        program_format = "<IIIIIIII"
        program = (1, 0, 0, 0, 0, 0, 5, load_alignment or 4096)
    else:
        program_format = "<IIQQQQQQ"
        program = (1, 5, 0, 0, 0, 0, 0, load_alignment or 16384)
    program_size = struct.calcsize(program_format)
    section_size = struct.calcsize(section_format)
    symbol_size = struct.calcsize(symbol_format)

    data = bytearray(header_size)
    program_offset = len(data)
    data.extend(struct.pack(program_format, *program))
    string_offset = len(data)
    data.extend(strings)
    while len(data) % 8:
        data.append(0)
    symbol_offset = len(data)
    data.extend(b"\0" * symbol_size)
    for name_offset in name_offsets:
        if elf_class == 1:
            data.extend(struct.pack(symbol_format, name_offset, 0, 0, export_binding << 4, 0, export_section))
        else:
            data.extend(struct.pack(symbol_format, name_offset, export_binding << 4, 0, export_section, 0, 0))
    text_offset = len(data)
    data.append(0xC3)
    while len(data) % 8:
        data.append(0)
    section_offset = len(data)

    sections = [
        (0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
        (0, 3, 0, 0, string_offset, len(strings), 0, 0, 1, 0),
        (0, 11, 0, 0, symbol_offset, symbol_size * (len(symbols) + 1), 1, 1, 8, symbol_size),
        (0, 1, 0x6, 0, text_offset, 1, 0, 0, 1, 0),
    ]
    for section in sections:
        data.extend(struct.pack(section_format, *section))
    data.extend(trailing_data)

    ident = b"\x7fELF" + bytes((elf_class, 1, 1)) + b"\0" * 9
    header = (
        ident,
        3,
        machine,
        1,
        0,
        program_offset,
        section_offset,
        0,
        header_size,
        program_size,
        1,
        section_size,
        len(sections),
        0,
    )
    data[:header_size] = struct.pack(header_format, *header)
    return bytes(data)


def manifest(source_sha: str = SOURCE_SHA) -> dict[str, object]:
    return {
        "name": "marmotkit-android",
        "version": "0.9.12",
        "tag": "marmotkit-v0.9.12",
        "source_sha": source_sha,
        "workspace_version": "0.9.12",
        "cargo_lock_sha256": "a" * 64,
        "rustc": "rustc 1.89.0",
        "cargo": "cargo 1.89.0",
        "android_ndk_home": "/opt/android/ndk/27.2.12479018",
        "android_api": "26",
        "contents": list(PREPARE.MANIFEST_CONTENTS),
        "elf_validation": PREPARE.ELF_METADATA_FILE,
    }


class MarmotKitArtifactPreparationTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.archive = self.root / "artifact.zip"
        self.lock = self.root / "MARMOT_VERSION"
        self.cache = self.root / "cache"

    def tearDown(self) -> None:
        self.temporary.cleanup()

    def write_archive(
        self,
        *,
        manifest_value: dict[str, object] | None = None,
        omitted: set[str] | None = None,
        extra: str | None = None,
        wrong_abi: str | None = None,
        missing_exports_abi: str | None = None,
        duplicate: str | None = None,
        raw_entry: str | None = None,
        symlink_entry: str | None = None,
        manifest_bytes: bytes | None = None,
        elf_metadata_value: dict[str, object] | None = None,
        load_alignment_overrides: dict[str, int] | None = None,
        archive_root: str = ROOT,
    ) -> None:
        """Build a synthetic Android archive with independently adjustable validation inputs."""
        omitted = omitted or set()
        load_alignment_overrides = load_alignment_overrides or {}
        entries: dict[str, bytes] = {
            relative: b"package fixture\n" for relative in PREPARE.KOTLIN_FILES
        }
        entries["kotlin/dev/ipf/marmotkit/marmot_uniffi.kt"] = (
            b"package fixture\n"
            b"public interface FixtureApi {}\n"
            b"fun uniffi_marmot_uniffi_checksum_method_fixture_call(): Short\n"
            b"if (lib.uniffi_marmot_uniffi_checksum_method_fixture_call() != 4242.toShort()) {}\n"
        )
        entries["kotlin/dev/ipf/marmotkit/MarmotAndroid.kt"] = (
            b"package fixture\n"
            b"object MarmotAndroid {\n"
            b"    fun initialize(context: Any) {}\n"
            b"}\n"
        )
        entries["kotlin/io/crates/keyring/Keyring.kt"] = (
            b"package fixture\n"
            b"class Keyring {\n"
            b"    companion object {\n"
            b"        external fun initializeNdkContext(context: Any)\n"
            b"    }\n"
            b"}\n"
        )
        for abi, (elf_class, machine) in PREPARE.ABI_MACHINES.items():
            if abi == wrong_abi:
                machine = 3 if machine != 3 else 183
            entries[f"jniLibs/{abi}/libmarmot_uniffi.so"] = fake_elf(
                elf_class,
                machine,
                include_exports=abi != missing_exports_abi,
                load_alignment=load_alignment_overrides.get(abi),
            )
        if elf_metadata_value is None:
            libraries = {}
            for abi, (elf_class, machine) in PREPARE.ABI_MACHINES.items():
                relative = f"jniLibs/{abi}/libmarmot_uniffi.so"
                libraries[relative] = {
                    "abi": abi,
                    "elf_class": 32 if elf_class == 1 else 64,
                    "load_alignments": [load_alignment_overrides.get(abi, 4096 if elf_class == 1 else 16384)],
                    "machine": machine,
                    "sha256": hashlib.sha256(entries[relative]).hexdigest(),
                }
            elf_metadata_value = {
                "schema_version": 1,
                "minimum_64bit_load_alignment": 16384,
                "libraries": libraries,
            }
        entries[PREPARE.ELF_METADATA_FILE] = json.dumps(elf_metadata_value).encode()
        entries["manifest.json"] = manifest_bytes or json.dumps(manifest_value or manifest()).encode()
        with zipfile.ZipFile(self.archive, "w", compression=zipfile.ZIP_DEFLATED) as output:
            for relative, data in entries.items():
                if relative not in omitted:
                    output.writestr(f"{archive_root}/{relative}", data)
            if extra:
                output.writestr(f"{archive_root}/{extra}", b"unexpected")
            if duplicate:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    output.writestr(f"{archive_root}/{duplicate}", entries[duplicate])
            if raw_entry:
                output.writestr(raw_entry, b"unsafe")
            if symlink_entry:
                info = zipfile.ZipInfo(f"{archive_root}/{symlink_entry}")
                info.external_attr = (stat.S_IFLNK | 0o777) << 16
                output.writestr(info, b"target")

    def write_lock(self, checksum: str | None = None) -> None:
        checksum = checksum or hashlib.sha256(self.archive.read_bytes()).hexdigest()
        self.lock.write_text(
            "\n".join(
                (
                    "schema=1",
                    "source=marmot-protocol/mdk",
                    f"mdk-sha={SOURCE_SHA}",
                    "mdk-short-sha=3fc4eb83",
                    "mdk-branch=master",
                    "features=otlp-export",
                    "artifact-id=0.9.12",
                    "artifact-tag=marmotkit-v0.9.12",
                    "artifact-url=https://invalid.example/artifact.zip",
                    f"artifact-sha256={checksum}",
                    f"archive-root={ROOT}",
                    "manifest-schema=mdk-android-v1",
                    "workspace-version=0.9.12",
                    "android-api=26",
                    "api-type-count=1",
                    "api-checksum-count=1",
                    "api-helper-declaration-count=5",
                ),
            )
            + "\n",
            encoding="utf-8",
        )

    def prepare(self) -> Path:
        return PREPARE.prepare(
            Namespace(
                lock=self.lock,
                cache_root=self.cache,
                artifact=self.archive,
                offline=True,
            ),
        )

    def assert_rejected(self, message: str) -> None:
        with self.assertRaisesRegex(PREPARE.PreparationError, message):
            self.prepare()

    def test_success_prepares_all_files_and_reuses_valid_cache(self) -> None:
        self.write_archive()
        self.write_lock()

        output = self.prepare()
        marker_mtime = (output / ".prepared.json").stat().st_mtime_ns
        reused = self.prepare()

        self.assertEqual(output, reused)
        self.assertEqual(marker_mtime, (output / ".prepared.json").stat().st_mtime_ns)
        for relative in PREPARE.PAYLOAD_FILES:
            self.assertTrue((output / relative).is_file(), relative)
        self.assertTrue((output / "prepared-files.sha256").is_file())
        api_signature = (output / "marmotkit-api-signature.txt").read_text(encoding="utf-8")
        self.assertIn("artifact-id=0.9.12", api_signature)
        self.assertIn("public interface FixtureApi", api_signature)
        self.assertIn("uniffi_marmot_uniffi_checksum_method_fixture_call=4242", api_signature)
        self.assertIn("MarmotAndroid.kt:object MarmotAndroid", api_signature)
        self.assertIn("MarmotAndroid.kt:fun initialize(context: Any)", api_signature)
        self.assertIn("Keyring.kt:external fun initializeNdkContext(context: Any)", api_signature)
        for relative in PREPARE.KOTLIN_FILES:
            self.assertIn(f"{relative}=", api_signature)

    def test_mutated_cache_and_marker_are_rebuilt_from_verified_archive(self) -> None:
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        binding = output / "kotlin/dev/ipf/marmotkit/marmot_uniffi.kt"
        binding.write_text("attacker-controlled\n", encoding="utf-8")
        marker = output / ".prepared.json"
        metadata = json.loads(marker.read_text(encoding="utf-8"))
        metadata["files"]["kotlin/dev/ipf/marmotkit/marmot_uniffi.kt"] = hashlib.sha256(binding.read_bytes()).hexdigest()
        marker.write_text(json.dumps(metadata), encoding="utf-8")

        self.prepare()

        self.assertIn("FixtureApi", binding.read_text(encoding="utf-8"))

    def test_extra_file_in_cached_tree_is_rebuilt_from_verified_archive(self) -> None:
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        injected = output / "kotlin/dev/ipf/marmotkit/Injected.kt"
        injected.write_text("attacker-controlled\n", encoding="utf-8")

        self.prepare()

        self.assertFalse(injected.exists())

    def test_symlink_in_cached_tree_is_rebuilt_from_verified_archive(self) -> None:
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        outside = Path(tempfile.mkdtemp())
        (outside / "Injected.kt").write_text("attacker-controlled\n", encoding="utf-8")
        link = output / "kotlin/dev/ipf/marmotkit/linked"
        link.symlink_to(outside, target_is_directory=True)
        pending = output / ".native-provenance.tmp"
        pending.symlink_to(output / "manifest.json")

        self.prepare()

        self.assertFalse(link.exists() or link.is_symlink())
        self.assertFalse(pending.is_symlink())

    def test_symlinked_prepared_root_is_replaced_from_verified_archive(self) -> None:
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        elsewhere = output.parent / "elsewhere"
        output.rename(elsewhere)
        output.symlink_to(elsewhere, target_is_directory=True)

        self.prepare()

        self.assertFalse(output.is_symlink())
        self.assertTrue((output / "manifest.json").is_file())

    def test_hard_linked_pending_provenance_cannot_rewrite_a_payload(self) -> None:
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        manifest = output / "manifest.json"
        before = manifest.read_bytes()
        os.link(manifest, output / ".native-provenance.tmp")

        self.prepare()

        self.assertEqual(before, manifest.read_bytes())

    def test_mutated_api_signature_and_marker_are_rebuilt(self) -> None:
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        signature = output / "marmotkit-api-signature.txt"
        signature.write_text("attacker-controlled\n", encoding="utf-8")
        marker = output / ".prepared.json"
        metadata = json.loads(marker.read_text(encoding="utf-8"))
        metadata["api_signature_sha256"] = hashlib.sha256(signature.read_bytes()).hexdigest()
        marker.write_text(json.dumps(metadata), encoding="utf-8")

        self.prepare()

        self.assertIn("uniffi-api-checksums", signature.read_text(encoding="utf-8"))

    def test_verified_override_is_persisted_for_offline_reuse(self) -> None:
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        self.archive.unlink()

        reused = PREPARE.prepare(
            Namespace(lock=self.lock, cache_root=self.cache, artifact=None, offline=True),
        )

        self.assertEqual(output, reused)

    def test_checksum_mismatch_fails_closed(self) -> None:
        self.write_archive()
        self.write_lock("0" * 64)
        self.assert_rejected("checksum mismatch")

    def test_provenance_mismatch_fails_closed(self) -> None:
        self.write_archive(manifest_value=manifest(source_sha="b" * 40))
        self.write_lock()
        self.assert_rejected("manifest source_sha mismatch")

    def test_unexpected_layout_fails_closed(self) -> None:
        self.write_archive(extra="kotlin/Unexpected.kt")
        self.write_lock()
        self.assert_rejected("unexpected archive entry")

    def test_missing_abi_fails_closed(self) -> None:
        self.write_archive(omitted={"jniLibs/x86_64/libmarmot_uniffi.so"})
        self.write_lock()
        self.assert_rejected("missing archive entries")

    def test_missing_elf_metadata_fails_closed(self) -> None:
        self.write_archive(omitted={PREPARE.ELF_METADATA_FILE})
        self.write_lock()
        self.assert_rejected("missing archive entries")

    def test_elf_metadata_checksum_mismatch_fails_closed(self) -> None:
        self.write_archive()
        with zipfile.ZipFile(self.archive) as archive:
            metadata = json.loads(archive.read(f"{ROOT}/{PREPARE.ELF_METADATA_FILE}"))
        metadata["libraries"][PREPARE.JNI_FILES[0]]["sha256"] = "0" * 64
        self.write_archive(elf_metadata_value=metadata)
        self.write_lock()
        self.assert_rejected("mismatched library checksum")

    def test_elf_metadata_alignment_mismatch_fails_closed(self) -> None:
        self.write_archive()
        with zipfile.ZipFile(self.archive) as archive:
            metadata = json.loads(archive.read(f"{ROOT}/{PREPARE.ELF_METADATA_FILE}"))
        metadata["libraries"][PREPARE.JNI_FILES[-1]]["load_alignments"] = [4096]
        self.write_archive(elf_metadata_value=metadata)
        self.write_lock()
        self.assert_rejected("mismatched load alignments")

    def test_64_bit_library_below_alignment_policy_fails_closed(self) -> None:
        self.write_archive(load_alignment_overrides={"x86_64": 4096})
        self.write_lock()
        self.assert_rejected("does not satisfy the 64-bit load alignment policy")

    def test_duplicate_entry_fails_closed(self) -> None:
        self.write_archive(duplicate="kotlin/dev/ipf/marmotkit/marmot_uniffi.kt")
        self.write_lock()
        self.assert_rejected("duplicate archive entry")

    def test_wrong_elf_architecture_fails_closed(self) -> None:
        self.write_archive(wrong_abi="arm64-v8a")
        self.write_lock()
        self.assert_rejected("wrong ELF architecture")

    def test_archive_entry_outside_root_fails_closed(self) -> None:
        self.write_archive(raw_entry="outside-root/payload")
        self.write_lock()
        self.assert_rejected("unsafe archive entry")

    def test_archive_parent_traversal_fails_closed(self) -> None:
        self.write_archive(raw_entry=f"{ROOT}/../payload")
        self.write_lock()
        self.assert_rejected("unsafe archive entry")

    def test_archive_backslash_path_fails_closed(self) -> None:
        self.write_archive(raw_entry=f"{ROOT}/unsafe\\payload")
        self.write_lock()
        self.assert_rejected("unsafe archive entry")

    def test_archive_symlink_fails_closed(self) -> None:
        symlink_entry = PREPARE.KOTLIN_FILES[1]
        self.write_archive(omitted={symlink_entry}, symlink_entry=symlink_entry)
        self.write_lock()
        self.assert_rejected("symbolic links are not allowed")

    def test_missing_elf_export_fails_closed(self) -> None:
        self.write_archive(missing_exports_abi="x86_64")
        self.write_lock()
        self.assert_rejected("missing expected export")

    def test_elf_names_outside_dynamic_symbol_table_are_rejected(self) -> None:
        decoy_names = b"\0".join(PREPARE.REQUIRED_ELF_EXPORTS) + b"\0"
        data = fake_elf(2, 62, include_exports=False, trailing_data=decoy_names)
        library = self.root / "libmarmot_uniffi.so"
        library.write_bytes(data)

        with self.assertRaisesRegex(PREPARE.PreparationError, "missing expected export"):
            PREPARE.validate_elf(library, "x86_64")

    def test_undefined_dynamic_symbols_are_rejected(self) -> None:
        library = self.root / "libmarmot_uniffi.so"
        library.write_bytes(fake_elf(2, 62, export_section=0))

        with self.assertRaisesRegex(PREPARE.PreparationError, "missing expected export"):
            PREPARE.validate_elf(library, "x86_64")

    def test_local_dynamic_symbols_are_rejected(self) -> None:
        library = self.root / "libmarmot_uniffi.so"
        library.write_bytes(fake_elf(2, 62, export_binding=0))

        with self.assertRaisesRegex(PREPARE.PreparationError, "missing expected export"):
            PREPARE.validate_elf(library, "x86_64")

    def test_malformed_manifest_fails_closed(self) -> None:
        self.write_archive(manifest_bytes=b"{")
        self.write_lock()
        self.assert_rejected("malformed artifact manifest")

    def test_duplicate_manifest_key_fails_closed(self) -> None:
        manifest_json = json.dumps(manifest())
        duplicate_manifest = manifest_json.replace('"name":', '"name": "duplicate", "name":', 1).encode()
        self.write_archive(manifest_bytes=duplicate_manifest)
        self.write_lock()
        self.assert_rejected("duplicate artifact manifest key")

    def test_offline_cache_miss_fails_closed(self) -> None:
        self.write_archive()
        self.write_lock()
        self.archive.unlink()

        with self.assertRaisesRegex(PREPARE.PreparationError, "not cached for offline use"):
            PREPARE.prepare(
                Namespace(lock=self.lock, cache_root=self.cache, artifact=None, offline=True),
            )

    def test_non_https_artifact_url_fails_closed(self) -> None:
        self.write_archive()
        self.write_lock()
        self.lock.write_text(
            self.lock.read_text(encoding="utf-8").replace(
                "https://invalid.example/artifact.zip",
                "file:///tmp/artifact.zip",
            ),
            encoding="utf-8",
        )
        self.assert_rejected("absolute HTTPS URL")

    def test_non_https_artifact_redirect_fails_closed(self) -> None:
        handler = PREPARE.HttpsOnlyRedirectHandler()
        request = PREPARE.urllib.request.Request("https://invalid.example/artifact.zip")

        with self.assertRaisesRegex(PREPARE.PreparationError, "redirect must use HTTPS"):
            handler.redirect_request(
                request,
                None,
                302,
                "Found",
                {},
                "http://invalid.example/artifact.zip",
            )

    def test_oversized_artifact_download_fails_closed(self) -> None:
        class FakeResponse(io.BytesIO):
            status = 200
            headers = {"Content-Length": str(PREPARE.MAX_ARCHIVE_DOWNLOAD_BYTES + 1)}

            def geturl(self) -> str:
                return "https://invalid.example/artifact.zip"

        opener = mock.Mock()
        opener.open.return_value = FakeResponse(b"")
        destination = self.root / "download.zip"

        with mock.patch.object(PREPARE.urllib.request, "build_opener", return_value=opener):
            with self.assertRaisesRegex(PREPARE.PreparationError, "compressed size limit"):
                PREPARE.download("https://invalid.example/artifact.zip", destination)

        self.assertFalse(destination.exists())

    def test_streamed_artifact_download_is_bounded_without_content_length(self) -> None:
        class FakeResponse(io.BytesIO):
            status = 200
            headers: dict[str, str] = {}

            def geturl(self) -> str:
                return "https://invalid.example/artifact.zip"

        opener = mock.Mock()
        opener.open.return_value = FakeResponse(b"12345")
        destination = self.root / "download.zip"

        with (
            mock.patch.object(PREPARE.urllib.request, "build_opener", return_value=opener),
            mock.patch.object(PREPARE, "MAX_ARCHIVE_DOWNLOAD_BYTES", 4),
        ):
            with self.assertRaisesRegex(PREPARE.PreparationError, "compressed size limit"):
                PREPARE.download("https://invalid.example/artifact.zip", destination)

        self.assertFalse(destination.exists())

    def test_workflow_token_authenticates_only_the_github_api_and_never_a_redirect(self) -> None:
        class FakeResponse(io.BytesIO):
            status = 200
            headers: dict[str, str] = {}

            def geturl(self) -> str:
                return "https://invalid.example/artifact.zip"

        cases = [
            ("https://api.github.com/repos/o/r/commits/rc-meta", "secret", "Bearer secret"),
            ("https://raw.githubusercontent.com/o/r/c/stable/latest.json", "secret", None),
            ("https://api.github.com/repos/o/r/commits/rc-meta", None, None),
            ("http://api.github.com/repos/o/r/commits/rc-meta", "secret", None),
        ]
        for url, token, expected in cases:
            with self.subTest(url=url, token=token):
                opener = mock.Mock()
                opener.open.return_value = FakeResponse(b"{}")
                environment = {"GITHUB_TOKEN": token} if token else {}
                with mock.patch.dict(PREPARE.os.environ, environment, clear=True):
                    PREPARE.download_once(url, self.root / "response.json", opener)
                request = opener.open.call_args.args[0]
                self.assertEqual(request.unredirected_hdrs.get("Authorization"), expected)
                # A header added with add_header would be copied onto a redirected request.
                self.assertNotIn("Authorization", request.headers)

    def test_transient_download_failure_retries_then_succeeds(self) -> None:
        class FakeResponse(io.BytesIO):
            status = 200
            headers: dict[str, str] = {}

            def geturl(self) -> str:
                return "https://invalid.example/artifact.zip"

        opener = mock.Mock()
        opener.open.side_effect = [
            PREPARE.urllib.error.URLError("temporary failure"),
            FakeResponse(b"verified bytes"),
        ]
        destination = self.root / "download.zip"

        with (
            mock.patch.object(PREPARE.urllib.request, "build_opener", return_value=opener),
            mock.patch.object(PREPARE.time, "sleep") as sleep,
        ):
            PREPARE.download("https://invalid.example/artifact.zip", destination)

        self.assertEqual(destination.read_bytes(), b"verified bytes")
        self.assertEqual(opener.open.call_count, 2)
        sleep.assert_called_once_with(1)

    def test_non_retryable_http_failure_is_not_retried(self) -> None:
        opener = mock.Mock()
        opener.open.side_effect = PREPARE.urllib.error.HTTPError(
            "https://invalid.example/artifact.zip",
            404,
            "Not Found",
            {},
            None,
        )
        destination = self.root / "download.zip"

        with (
            mock.patch.object(PREPARE.urllib.request, "build_opener", return_value=opener),
            mock.patch.object(PREPARE.time, "sleep") as sleep,
        ):
            with self.assertRaises(PREPARE.urllib.error.HTTPError):
                PREPARE.download("https://invalid.example/artifact.zip", destination)

        self.assertEqual(opener.open.call_count, 1)
        sleep.assert_not_called()
        self.assertFalse(destination.exists())

    def test_transient_download_failure_stops_after_three_attempts(self) -> None:
        opener = mock.Mock()
        opener.open.side_effect = PREPARE.urllib.error.HTTPError(
            "https://invalid.example/artifact.zip",
            503,
            "Unavailable",
            {},
            None,
        )
        destination = self.root / "download.zip"

        with (
            mock.patch.object(PREPARE.urllib.request, "build_opener", return_value=opener),
            mock.patch.object(PREPARE.time, "sleep") as sleep,
        ):
            with self.assertRaises(PREPARE.urllib.error.HTTPError):
                PREPARE.download("https://invalid.example/artifact.zip", destination)

        self.assertEqual(opener.open.call_count, 3)
        self.assertEqual(sleep.call_args_list, [mock.call(1), mock.call(2)])
        self.assertFalse(destination.exists())

    def test_native_provenance_binds_lock_and_verified_libraries_without_reachability_claim(self) -> None:
        """A warm cache regenerates provenance for the exact lock and native bytes."""
        self.write_archive()
        self.write_lock()
        output = self.prepare()
        path = output / "native-provenance.json"
        record = json.loads(path.read_text())
        self.assertEqual(record["lock_sha256"], PREPARE.sha256(self.lock))
        self.assertEqual(record["source_sha"], SOURCE_SHA)
        self.assertEqual(record["artifact_sha256"], PREPARE.sha256(self.archive))
        self.assertEqual(record["crate_reachability"]["status"], "unverified")
        self.assertEqual(record["features"]["status"], "unverified")
        for library in record["libraries"]:
            self.assertEqual(library["sha256"], PREPARE.sha256(output / "jniLibs" / library["abi"] / "libmarmot_uniffi.so"))
        path.write_text('{"source_sha":"wrong"}')
        self.prepare()
        self.assertEqual(json.loads(path.read_text()), record)

    def test_native_manifest_features_must_match_android_lock(self) -> None:
        """Upstream attestation cannot silently disagree with the Android feature pin."""
        properties = {"features": "alpha,beta"}
        self.assertEqual(PREPARE.native_features({"features": ["beta", "alpha"]}, properties)["status"], "matched_manifest")
        for features in [["alpha"], ["alpha", "alpha"], [], "alpha,beta", [None]]:
            with self.assertRaises(PREPARE.PreparationError):
                PREPARE.native_features({"features": features}, properties)

    def test_warm_preparation_validates_cached_bytes_once(self) -> None:
        """Avoid reading every prepared library twice on an unchanged cache hit."""
        self.write_archive(); self.write_lock(); self.prepare()
        with mock.patch.object(PREPARE, "validate_prepared", wraps=PREPARE.validate_prepared) as validate:
            self.prepare()
        self.assertEqual(validate.call_count, 1)

    def test_api_signature_count_drift_fails_closed(self) -> None:
        self.write_archive()
        self.write_lock()
        self.lock.write_text(
            self.lock.read_text(encoding="utf-8").replace("api-type-count=1", "api-type-count=2"),
            encoding="utf-8",
        )
        self.assert_rejected("API signature count mismatch")

    def test_unsupported_manifest_schema_fails_closed(self) -> None:
        self.write_archive()
        self.write_lock()
        self.lock.write_text(
            self.lock.read_text(encoding="utf-8").replace(
                "manifest-schema=mdk-android-v1",
                "manifest-schema=mdk-android-v2",
            ),
            encoding="utf-8",
        )
        self.assert_rejected("unsupported artifact manifest schema")

    def rc_publication(self, *, sidecar_digest: str | None = None) -> dict[str, bytes]:
        """Create a published RC and an isolated checkout using an older Stable pin."""
        version = "0.10.0-rc.2"
        tag = f"marmotkit-v{version}"
        bundle_root = f"marmotkit-android-{version}"
        manifest_value = {**manifest(), "tag": tag, "version": version, "workspace_version": "0.10.0-dev"}
        self.write_archive(manifest_value=manifest_value, archive_root=bundle_root)
        bundle_sha = PREPARE.sha256(self.archive)
        bundle_name = f"{bundle_root}.zip"
        sidecar = f"{sidecar_digest or bundle_sha}  {bundle_name}\n".encode()
        payloads = {bundle_name: self.archive.read_bytes(), f"{bundle_name}.sha256": sidecar}
        assets = [
            {
                "name": name,
                "url": f"{SYNC.MDK_URL}/releases/download/{tag}/{name}",
                "size": len(data),
                "sha256": hashlib.sha256(data).hexdigest(),
            }
            for name, data in payloads.items()
        ]
        metadata = {
            "schema": 2, "channel": "rc", "version": version, "base_version": "0.10.0",
            "source_sha": SOURCE_SHA, "impact": "minor",
            "workflow_run": f"{SYNC.MDK_URL}/actions/runs/42",
            "tracks": {"marmotkit": {"tag": tag, "assets": assets}},
        }
        self.lock = self.root / SYNC.LOCK_PATH
        self.lock.parent.mkdir(parents=True)
        self.write_lock(checksum="f" * 64)
        commands = (
            ["init", "-b", "master"],
            ["add", str(SYNC.LOCK_PATH)],
            ["-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
             "commit", "--no-gpg-sign", "-m", "Stable pin"],
            ["update-ref", "refs/remotes/origin/develop", "HEAD"],
            ["switch", "-c", "rc-test"],
        )
        for command in commands:
            subprocess.run(["git", *command], cwd=self.root, check=True, capture_output=True)
        return {
            SYNC.RC_META_REF_URL: json.dumps({"sha": RC_META_COMMIT}).encode(),
            RC_META_URL: json.dumps(metadata).encode(),
            **{asset["url"]: payloads[asset["name"]] for asset in assets},
        }

    def run_rc_sync(self, payloads: dict[str, bytes], *args: str) -> tuple[int, str]:
        """Run the actual command in the fixture, substituting only published bytes."""
        output = io.StringIO()

        def download(url: str, destination: Path) -> None:
            """Serve the three published fixture files by URL."""
            destination.write_bytes(payloads[url])

        with (
            mock.patch.object(SYNC, "ROOT", self.root),
            mock.patch.object(PREPARE, "download", side_effect=download),
            mock.patch("sys.argv", ["sync_marmotkit_rc.py", *args]),
            redirect_stdout(output),
            redirect_stderr(output),
        ):
            result = SYNC.main()
        return result, output.getvalue()

    def test_rc_sync_previews_and_requires_exact_feature_confirmation_before_apply(self) -> None:
        """A reviewed RC replaces one lock and repeating the command skips the artifacts."""
        payloads = self.rc_publication()
        before = self.lock.read_bytes()
        code, output = self.run_rc_sync(payloads)
        self.assertEqual(code, 0, output)
        self.assertIn("+artifact-id=0.10.0-rc.2", output)
        self.assertIn(f"/blob/{RC_META_COMMIT}/rc/signature_delta.json", output)
        self.assertEqual(self.lock.read_bytes(), before)

        metadata_only = {url: payloads[url] for url in (SYNC.RC_META_REF_URL, RC_META_URL)}
        code, output = self.run_rc_sync(
            metadata_only, "--apply", "0.10.0-rc.1", "--verified-features"
        )
        self.assertEqual(code, 1, output)
        self.assertIn("preview that RC before applying", output)
        self.assertEqual(self.lock.read_bytes(), before)

        code, output = self.run_rc_sync(payloads, "--apply", "0.10.0-rc.2")
        self.assertEqual(code, 1, output)
        self.assertIn("verify builder evidence", output)
        self.assertEqual(self.lock.read_bytes(), before)

        code, output = self.run_rc_sync(payloads, "--apply", "0.10.0-rc.2", "--verified-features")
        self.assertEqual(code, 0, output)
        pin = PREPARE.parse_properties(self.lock)
        self.assertEqual(pin["artifact-id"], "0.10.0-rc.2")
        self.assertEqual(pin["artifact-sha256"], PREPARE.sha256(self.archive))
        self.assertEqual(pin["workspace-version"], "0.10.0-dev")
        self.assertEqual(pin["api-helper-declaration-count"], "5")
        code, output = self.run_rc_sync(metadata_only, "--apply", "0.10.0-rc.2")
        self.assertEqual(code, 0, output)
        self.assertIn("coordinates already match rc-meta", output)

    def test_rc_sync_rejects_disagreeing_checksums_and_master(self) -> None:
        """A contradictory sibling checksum or production checkout leaves the pin intact."""
        payloads = self.rc_publication(sidecar_digest="a" * 64)
        before = self.lock.read_bytes()
        code, output = self.run_rc_sync(payloads, "--apply", "0.10.0-rc.2")
        self.assertEqual(code, 1, output)
        self.assertIn("checksum disagrees with rc-meta", output)
        self.assertEqual(self.lock.read_bytes(), before)

        subprocess.run(["git", "switch", "master"], cwd=self.root, check=True, capture_output=True)
        code, output = self.run_rc_sync({}, "--apply", "0.10.0-rc.2")
        self.assertEqual(code, 1, output)
        self.assertIn("run on develop or a branch based on it", output)
        self.assertEqual(self.lock.read_bytes(), before)

    def test_rc_sync_exports_unverified_features_for_draft_review(self) -> None:
        """A draft proposal records missing evidence and leaves the checkout pin alone."""
        payloads = self.rc_publication()
        before = self.lock.read_bytes()
        proposal = self.root / "proposal"
        code, output = self.run_rc_sync(payloads, "--proposal-dir", str(proposal))
        self.assertEqual(code, 0, output)
        metadata = json.loads((proposal / "proposal.json").read_bytes())
        self.assertEqual(metadata["metadata_commit"], RC_META_COMMIT)
        self.assertIs(metadata["manifest_features_verified"], False)
        self.assertEqual(PREPARE.parse_properties(proposal / "MARMOT_VERSION")["artifact-id"], "0.10.0-rc.2")
        self.assertEqual(self.lock.read_bytes(), before)


if __name__ == "__main__":
    unittest.main()
