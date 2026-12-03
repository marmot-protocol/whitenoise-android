"""Tests for the type-resolved detekt probe check."""
import tempfile
import unittest
from pathlib import Path

from scripts.check_type_resolved_detekt_probes import PROBE, RULES, analysis_errors, check, findings

PROBE_PATH = f"/work/{PROBE}"


class TypeResolvedDetektProbeTest(unittest.TestCase):
    def test_every_rule_once_on_the_probe_passes(self):
        """One finding per rule on the probe file and nothing else is the healthy gate."""
        self.assertEqual([], check([(PROBE_PATH, rule) for rule in RULES]))

    def test_a_silent_rule_fails(self):
        """A rule that stopped resolving types reports nothing and must fail the check."""
        found = [(PROBE_PATH, rule) for rule in RULES if rule != "MissingUseCall"]
        self.assertEqual(1, len(check(found)))

    def test_a_finding_outside_the_probe_fails(self):
        """A real violation elsewhere is reported instead of hidden behind the expected failure."""
        found = [(PROBE_PATH, rule) for rule in RULES] + [("/work/app/Other.kt", "MissingUseCall")]
        self.assertIn("Other.kt", check(found)[0])

    def test_analysis_errors_are_counted_from_the_detekt_warning(self):
        """A run that could not resolve some types is counted, and a clean run counts zero."""
        noisy = "There were 270 compiler errors found during analysis. This affects accuracy of reporting."
        self.assertEqual(270, analysis_errors(noisy))
        self.assertEqual(0, analysis_errors("BUILD FAILED in 1m"))

    def test_report_parsing_strips_the_detekt_prefix(self):
        """Checkstyle sources read as bare rule names with their file paths."""
        report = (
            '<checkstyle><file name="/work/A.kt">'
            '<error line="1" source="detekt.MissingUseCall" message="m"/></file></checkstyle>'
        )
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "report.xml"
            path.write_text(report)
            self.assertEqual([("/work/A.kt", "MissingUseCall")], findings(path))


if __name__ == "__main__":
    unittest.main()
