"""Regression coverage for the Portuguese invitation repair guidance."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

INVITE_FAILURE_KEYS = (
    "error_missing_key_package",
    "error_missing_key_package_for",
    "error_invalid_key_package",
    "error_invalid_key_package_for",
    "error_incompatible_key_package",
    "error_incompatible_key_package_for",
    "error_obsolete_key_package",
    "error_obsolete_key_package_for",
)


class InviteFailureLocalizationTest(unittest.TestCase):
    def test_portuguese_invite_failure_guidance_avoids_uncontracted_demonstrative(self):
        resources = Path(__file__).resolve().parents[1] / "app/src/main/res"
        # Parse only this repository's checked-in Android resource, never external XML.
        root = ET.parse(resources / "values-pt/strings.xml").getroot()
        for key in INVITE_FAILURE_KEYS:
            node = root.find(f"string[@name='{key}']")
            self.assertIsNotNone(node, f"Missing Portuguese string {key}")
            assert node is not None
            message = (node.text or "").strip()
            self.assertTrue(message, f"Empty Portuguese string {key}")
            self.assertNotIn("de esta pessoa", message.lower(), f"Uncontracted demonstrative in {key}: {message}")


if __name__ == "__main__":
    unittest.main()
