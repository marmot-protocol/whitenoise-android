#!/usr/bin/env python3
"""Fixture tests for the signed ARM64 APK size budgets; no Android SDK needed."""
from __future__ import annotations

import copy
from contextlib import redirect_stderr, redirect_stdout
import importlib.util
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

SCRIPT = Path(__file__).with_name("check-apk-size-budget.py")
REPO = SCRIPT.resolve().parents[2]
CONFIG = REPO / "config/apk-size-budgets.json"
MIB = 1024 * 1024
spec = importlib.util.spec_from_file_location("apk_size_budget", SCRIPT)
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)


class ApkSizeBudgetTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.apk = self.root / "candidate with spaces.apk"
        self.config = self.root / "budgets.json"
        # Keep real provenance fields while giving small fixtures a 1 MiB budget.
        self.policy = json.loads(CONFIG.read_text(encoding="utf-8"))
        for budget in self.policy["budgets"].values():
            budget["baseline"]["apk_bytes"] = 1024
            budget["growth_percent"] = 10
            budget["max_apk_bytes"] = MIB
        self.write_config(self.policy)
        self.make_apk()

    def write_config(self, document):
        self.config.write_text(json.dumps(document), encoding="utf-8")

    def make_apk(self, *, omit=(), abi="arm64-v8a", dex="classes.dex", size=None):
        entries = {
            "AndroidManifest.xml": b"fixture manifest",
            dex: b"fixture dex payload",
            f"lib/{abi}/libmarmot_uniffi.so": b"fixture native library",
            "assets/padding": b"",
        }
        entries = {name: value for name, value in entries.items() if name not in omit}

        def write():
            with zipfile.ZipFile(self.apk, "w", compression=zipfile.ZIP_STORED) as archive:
                for name, value in entries.items():
                    archive.writestr(name, value)

        write()
        if size is not None:
            padding = size - self.apk.stat().st_size
            self.assertGreaterEqual(padding, 0)
            entries["assets/padding"] = b"p" * padding
            write()
            self.assertEqual(self.apk.stat().st_size, size)

    def invoke(self, flavor="staging", apk=None, config=None):
        output, error = io.StringIO(), io.StringIO()
        with redirect_stdout(output), redirect_stderr(error):
            result = checker.main([
                str(self.apk if apk is None else apk), "--flavor", flavor,
                "--config", str(self.config if config is None else config),
            ])
        return result, output.getvalue() + error.getvalue()

    def assert_rejected(self, **arguments):
        result, message = self.invoke(**arguments)
        self.assertEqual(result, 1, message)
        self.assertTrue(message.strip(), "Validation failure must explain its cause")
        return message

    def test_both_flavors_accept_below_and_exact_budget(self):
        for size in (MIB - 1, MIB):
            self.make_apk(size=size)
            for flavor in ("staging", "production"):
                with self.subTest(size=size, flavor=flavor):
                    budget = checker.load_budget(self.config, flavor)
                    checker.check_apk(self.apk, flavor, budget)
                    result, message = self.invoke(flavor)
                    self.assertEqual(result, 0, message)

    def test_one_byte_over_budget_fails_before_zip_is_read(self):
        self.make_apk(size=MIB + 1)
        with patch.object(checker.zipfile, "ZipFile", side_effect=AssertionError("ZIP must not be opened")):
            for flavor in ("staging", "production"):
                with self.subTest(flavor=flavor):
                    message = self.assert_rejected(flavor=flavor)
                    self.assertIn(flavor, message)
                    self.assertIn(str(MIB + 1), message.replace(",", ""))
                    self.assertIn(str(MIB), message.replace(",", ""))
                    self.assertIn("over by 1 bytes", message.lower())

    def test_rejects_missing_directory_symlink_and_empty_inputs(self):
        link = self.root / "symlink.apk"
        link.symlink_to(self.apk)
        empty = self.root / "empty.apk"
        empty.touch()
        for path in (self.root / "missing.apk", self.root, link, empty):
            with self.subTest(path=path.name):
                self.assert_rejected(apk=path)

    def test_rejects_invalid_and_truncated_archives(self):
        self.apk.write_bytes(b"not an APK ZIP")
        self.assert_rejected()
        self.make_apk()
        self.apk.write_bytes(self.apk.read_bytes()[:-22])
        self.assert_rejected()

    def test_rejects_empty_zip_and_missing_apk_components(self):
        with zipfile.ZipFile(self.apk, "w"):
            pass
        self.assert_rejected()
        for name in ("AndroidManifest.xml", "classes.dex", "lib/arm64-v8a/libmarmot_uniffi.so"):
            with self.subTest(missing=name):
                self.make_apk(omit=(name,))
                self.assert_rejected()
        self.make_apk(omit=("lib/arm64-v8a/libmarmot_uniffi.so",))
        with zipfile.ZipFile(self.apk, "a") as archive:
            archive.writestr("lib/arm64-v8a/libunrelated.so", b"other native library")
        self.assert_rejected()

    def test_rejects_wrong_and_mixed_native_abis(self):
        self.make_apk(abi="x86_64")
        self.assert_rejected()
        self.make_apk()
        with zipfile.ZipFile(self.apk, "a") as archive:
            archive.writestr("lib/x86_64/libother.so", b"wrong-ABI library")
        self.assert_rejected()

    def test_numbered_dex_alone_does_not_replace_primary_dex(self):
        for dex in ("classes2.dex", "classes10.dex"):
            with self.subTest(dex=dex):
                self.make_apk(dex=dex)
                self.assert_rejected()

    def test_rejects_duplicate_zip_entries(self):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.apk, "a") as archive:
                archive.writestr("classes.dex", b"duplicate DEX payload")
        self.assert_rejected()

    def test_rejects_corrupt_payload_crc(self):
        with zipfile.ZipFile(self.apk) as archive:
            entry = archive.getinfo("classes.dex")
            offset = entry.header_offset + 30 + len(entry.filename.encode("utf-8")) + len(entry.extra)
        data = bytearray(self.apk.read_bytes())
        data[offset] ^= 1
        self.apk.write_bytes(data)
        self.assert_rejected()

    def test_rejects_unreadable_apk(self):
        original_open = Path.open

        def unreadable(path, *args, **kwargs):
            if path == self.apk:
                raise PermissionError("fixture APK is unreadable")
            return original_open(path, *args, **kwargs)

        with patch.object(Path, "open", unreadable):
            self.assert_rejected()

    def test_rejects_missing_malformed_and_invalid_budget_configurations(self):
        self.assert_rejected(config=self.root / "missing.json")
        self.config.write_text("{invalid json", encoding="utf-8")
        self.assert_rejected()
        for document in ([], {}, {"schema": 1, "budgets": []}):
            with self.subTest(document=document):
                self.write_config(document)
                self.assert_rejected()

    def test_rejects_bad_schema_and_missing_or_unknown_flavors(self):
        for schema in (0, 2, True, "1", None):
            document = copy.deepcopy(self.policy)
            document["schema"] = schema
            self.write_config(document)
            with self.subTest(schema=schema):
                self.assert_rejected()
        for absent in ("staging", "production"):
            document = copy.deepcopy(self.policy)
            del document["budgets"][absent]
            self.write_config(document)
            with self.subTest(absent=absent):
                self.assert_rejected()
        document = copy.deepcopy(self.policy)
        document["budgets"]["preview"] = copy.deepcopy(document["budgets"]["staging"])
        self.write_config(document)
        self.assert_rejected()

    def test_rejects_duplicate_config_fields(self):
        document = json.dumps(self.policy)
        self.config.write_text(document.replace('"schema": 1', '"schema": 2, "schema": 1'), encoding="utf-8")
        self.assert_rejected()

    def test_rejects_non_integer_non_positive_or_inconsistent_limits(self):
        for field in ("max_apk_bytes", "growth_percent", "apk_bytes"):
            invalid = (-1, True, "1024", 1.5, None)
            if field != "growth_percent":
                invalid += (0,)
            for value in invalid:
                with self.subTest(field=field, value=value):
                    document = copy.deepcopy(self.policy)
                    budget = document["budgets"]["staging"]
                    target = budget["baseline"] if field == "apk_bytes" else budget
                    target[field] = value
                    self.write_config(document)
                    self.assert_rejected()
        for inconsistent in (MIB - 1, MIB + 1):
            document = copy.deepcopy(self.policy)
            document["budgets"]["staging"]["max_apk_bytes"] = inconsistent
            self.write_config(document)
            self.assert_rejected()

    def test_zero_growth_and_rounding_up_to_next_mib(self):
        for baseline, growth, maximum in ((MIB, 0, MIB), (MIB, 1, 2 * MIB), (MIB + 1, 0, 2 * MIB)):
            document = copy.deepcopy(self.policy)
            budget = document["budgets"]["production"]
            budget["baseline"]["apk_bytes"] = baseline
            budget["growth_percent"] = growth
            budget["max_apk_bytes"] = maximum
            self.write_config(document)
            with self.subTest(baseline=baseline, growth=growth):
                selected = checker.load_budget(self.config, "production")
                self.assertEqual(selected["max_apk_bytes"], maximum)

    def test_growth_allowance_stops_at_200_percent(self):
        """Accept a 200% allowance and reject 201% even when the arithmetic matches."""
        budget = self.policy["budgets"]["production"]
        budget["baseline"]["apk_bytes"] = MIB
        budget["growth_percent"] = 200
        budget["max_apk_bytes"] = 3 * MIB
        self.write_config(self.policy)
        self.assertEqual(checker.load_budget(self.config, "production")["max_apk_bytes"], 3 * MIB)
        budget["growth_percent"] = 201
        budget["max_apk_bytes"] = 4 * MIB
        self.write_config(self.policy)
        self.assert_rejected()

    def test_production_limit_cannot_exceed_the_updater_limit(self):
        """Keep a new baseline from allowing APKs that installed apps refuse to download."""
        budget = self.policy["budgets"]["production"]
        budget["baseline"]["apk_bytes"] = 124890181
        budget["growth_percent"] = 114
        budget["max_apk_bytes"] = 255 * MIB
        self.write_config(self.policy)
        self.assertEqual(checker.load_budget(self.config, "production")["max_apk_bytes"], 255 * MIB)
        budget["growth_percent"] = 115
        budget["max_apk_bytes"] = 257 * MIB
        self.write_config(self.policy)
        self.assert_rejected()

    def test_cli_rejects_unknown_or_missing_flavor(self):
        for arguments in ([str(self.apk)], [str(self.apk), "--flavor", "preview"]):
            with self.subTest(arguments=arguments), redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as error:
                    checker.main(arguments)
                self.assertEqual(error.exception.code, 2)

    def test_default_policy_works_outside_repository_working_directory(self):
        result = subprocess.run(
            [sys.executable, "-B", str(SCRIPT.resolve()), str(self.apk), "--flavor", "staging"],
            cwd=self.root, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


class ApkSizeBudgetIntegrationTest(unittest.TestCase):
    def test_staging_gate_is_mandatory_before_signed_apk_upload(self):
        verifier = (REPO / ".github/scripts/verify-staging-apk-transport.sh").read_text()
        command = 'python3 "$script_dir/check-apk-size-budget.py" "$apk" --flavor staging'
        self.assertIn("set -euo pipefail", verifier)
        self.assertIn(command, verifier)
        self.assertLess(verifier.index(command), verifier.index("apkanalyzer manifest application-id"))
        self.assertNotIn("104857600", verifier)

        workflow = (REPO / ".github/workflows/android-staging-apk.yml").read_text()
        before_upload, marker, _ = workflow.partition("- name: Upload staging APK")
        self.assertTrue(marker)
        gate = before_upload.split("- name: Verify transport-safe staging APK", 1)[1].split("- name:", 1)[0]
        self.assertIn('[[ ${#apks[@]} -eq 1 ]]', gate)
        self.assertIn('.github/scripts/verify-staging-apk-transport.sh "${apks[0]}"', gate)
        self.assertNotIn("continue-on-error", gate)

    def test_production_gate_precedes_bundle_copy_and_mandatory_upload(self):
        prepare = (REPO / "scripts/prepare-production-release.sh").read_text()
        command = 'python3 "$repo_dir/.github/scripts/check-apk-size-budget.py" "$apk_source" --flavor production'
        self.assertIn("set -euo pipefail", prepare)
        self.assertIn(command, prepare)
        self.assertLess(prepare.index(command), prepare.index('cp "$apk_source" "$apk_output"'))

        workflow = (REPO / ".github/workflows/android-production-release.yml").read_text()
        before_upload, marker, _ = workflow.partition("- name: Upload verified release bundle")
        self.assertTrue(marker)
        build = before_upload.split("- name: Build verified APK and Play bundle", 1)[1]
        self.assertIn('run: ./scripts/prepare-production-release.sh --expected-version "$EXPECTED_VERSION"', build)
        self.assertNotIn("continue-on-error", build)

    def test_budget_fixtures_run_in_both_release_tooling_jobs(self):
        for name in ("android-ci.yml", "android-staging-apk.yml"):
            with self.subTest(workflow=name):
                workflow = (REPO / ".github/workflows" / name).read_text()
                tooling = workflow.split("- name: Test release and staging transport tooling", 1)[1]
                tooling = tooling.split("- name:", 1)[0]
                self.assertIn("python3 .github/scripts/test-apk-size-budget.py", tooling)
                self.assertNotIn("continue-on-error", tooling)

    def test_budget_rejection_keeps_reports_without_uploading_rejected_apks(self):
        for flavor, filename, upload_step in (
            ("staging", "android-staging-apk.yml", "Upload staging APK"),
            ("production", "android-production-release.yml", "Upload verified release bundle"),
        ):
            with self.subTest(flavor=flavor):
                workflow = (REPO / ".github/workflows" / filename).read_text()
                for name in (f"Report {flavor} APK size by component", f"Retain {flavor} APK size report"):
                    step = workflow.split(f"- name: {name}", 1)[1].split("- name:", 1)[0]
                    self.assertIn("if: ${{ !cancelled() }}", step)
                    self.assertIn("continue-on-error: true", step)
                report = workflow.split(f"- name: Report {flavor} APK size by component", 1)[1]
                report = report.split("- name:", 1)[0]
                self.assertIn(f"app/build/outputs/apk/{flavor}Zapstore/release", report)
                upload = workflow.split(f"- name: {upload_step}\n", 1)[1]
                # Upload can be the job's last step. Stop before the next job,
                # whose own conditions must not be mistaken for upload options.
                upload = re.split(r"(?m)^ {0,6}\S", upload, maxsplit=1)[0]
                self.assertNotIn("if:", upload)
                self.assertNotIn("continue-on-error", upload)


if __name__ == "__main__":
    unittest.main()
