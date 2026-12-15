#!/usr/bin/env python3
from __future__ import annotations

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("generate-audit-attestation.py")
BASE_ENV = {
    "GITHUB_ACTIONS": "true",
    "GITHUB_REPOSITORY": "marmot-protocol/whitenoise-android",
    "GITHUB_WORKFLOW": "Android Staging APK",
    "GITHUB_REF": "refs/heads/develop",
    "GITHUB_EVENT_NAME": "schedule",
    "GITHUB_ACTOR": "Datawav",
    "GITHUB_SHA": "1" * 40,
    "WHITENOISE_AUDIT_OTLP_ENDPOINT": "https://audit.invalid/v1/logs",
    "WHITENOISE_AUDIT_OTLP_AUTH_TOKEN": "secret-test-token",
}
EXPECTED_KEYS = {
    "schema_version",
    "package_name",
    "build_environment",
    "source_revision",
    "workflow",
    "audit_endpoint_configured",
    "audit_auth_configured",
    "runtime_audit_required",
    "data_mode",
}


class GenerateAuditAttestationTest(unittest.TestCase):
    def run_generator(self, overrides: dict[str, str] | None = None) -> tuple[subprocess.CompletedProcess[str], str]:
        env = os.environ.copy()
        # The signed staging job exports the qualified commit to every step.
        env.pop("STAGING_SOURCE_SHA", None)
        env.update(BASE_ENV)
        env.update(overrides or {})
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "attestation.json"
            result = subprocess.run(
                [str(SCRIPT), str(output)],
                env=env,
                text=True,
                capture_output=True,
                check=False,
            )
            payload = output.read_text(encoding="utf-8") if output.exists() else ""
        return result, payload

    def test_generates_exact_secret_free_schema(self) -> None:
        result, payload = self.run_generator()
        self.assertEqual(0, result.returncode, result.stderr)
        value = json.loads(payload)
        self.assertEqual(EXPECTED_KEYS, set(value))
        self.assertEqual("dev.ipf.whitenoise.android.staging", value["package_name"])
        self.assertEqual("1" * 40, value["source_revision"])
        self.assertEqual("android-staging-apk", value["workflow"])
        self.assertIs(value["audit_endpoint_configured"], True)
        self.assertIs(value["audit_auth_configured"], True)
        self.assertIs(value["runtime_audit_required"], True)
        self.assertEqual("obfuscated_sensitive_data", value["data_mode"])
        self.assertNotIn(BASE_ENV["WHITENOISE_AUDIT_OTLP_ENDPOINT"], payload)
        self.assertNotIn(BASE_ENV["WHITENOISE_AUDIT_OTLP_AUTH_TOKEN"], payload)

    def test_attests_the_qualified_staging_source(self) -> None:
        """A scheduled fallback build attests the commit it built, not the run's develop head."""
        result, payload = self.run_generator({"STAGING_SOURCE_SHA": "2" * 40})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("2" * 40, json.loads(payload)["source_revision"])
        result, payload = self.run_generator({"STAGING_SOURCE_SHA": "short"})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("STAGING_SOURCE_SHA", result.stderr)
        self.assertEqual("", payload)

    def test_rejects_missing_endpoint(self) -> None:
        result, payload = self.run_generator({"WHITENOISE_AUDIT_OTLP_ENDPOINT": ""})
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("", payload)

    def test_rejects_missing_auth(self) -> None:
        result, payload = self.run_generator({"WHITENOISE_AUDIT_OTLP_AUTH_TOKEN": ""})
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("", payload)

    def test_rejects_v4_endpoint(self) -> None:
        """A v4 upload path cannot stand in for the v5 OTLP logs endpoint."""
        result, payload = self.run_generator({"WHITENOISE_AUDIT_OTLP_ENDPOINT": "https://audit.invalid/upload"})
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("", payload)

    def test_rejects_v5_endpoint_with_unusable_authority_or_extra_url_parts(self) -> None:
        """Attestation rejects URL forms that the Android sender also disables."""
        for endpoint in (
            "https://audit.invalid/v1/logs?key=1",
            "https://audit.invalid/v1/logs?",
            "https://audit.invalid/v1/logs#fragment",
            "https://user:pass@audit.invalid/v1/logs",
            "https://audit.invalid:bad/v1/logs",
            "https:///v1/logs",
            "https://audit*.invalid/v1/logs",
            "https://audit..invalid/v1/logs",
            "https://audit_invalid/v1/logs",
            "https://256.256.256.256/v1/logs",
        ):
            with self.subTest(endpoint=endpoint):
                result, payload = self.run_generator({"WHITENOISE_AUDIT_OTLP_ENDPOINT": endpoint})
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", payload)

    def test_rejects_untrusted_workflow_or_ref(self) -> None:
        for overrides in (
            {"GITHUB_WORKFLOW": "Android CI"},
            {"GITHUB_EVENT_NAME": "push"},
            {"GITHUB_REF": "refs/heads/master"},
            {"GITHUB_REF": "refs/pull/123/merge"},
            {"GITHUB_SHA": "short"},
            {"GITHUB_ACTIONS": "false"},
        ):
            with self.subTest(overrides=overrides):
                result, payload = self.run_generator(overrides)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", payload)

    def test_manual_dispatch_is_limited_to_develop(self) -> None:
        result, payload = self.run_generator(
            {
                "GITHUB_EVENT_NAME": "workflow_dispatch",
                "GITHUB_REF": "refs/heads/develop",
                "GITHUB_ACTOR": "erskingardner",
            },
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(payload)

        for ref in (
            "refs/heads/contributor/change",
            "refs/heads/datawav/trusted-staging-audit",
            "refs/heads/master",
            "refs/tags/staging/2026.12.04",
        ):
            with self.subTest(ref=ref):
                result, payload = self.run_generator(
                    {"GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": ref},
                )
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", payload)


if __name__ == "__main__":
    unittest.main()
