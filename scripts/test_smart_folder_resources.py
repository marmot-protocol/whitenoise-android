"""Flag obsolete folder labels when the rule editor changes."""

from pathlib import Path
import re
import unittest
from xml.etree import ElementTree


MAIN = Path(__file__).resolve().parents[1] / "app/src/main"


class SmartFolderResourcesTest(unittest.TestCase):
    def test_editor_labels_have_production_references(self):
        """Check the editor's string and plural declarations against Android source."""
        labels = ElementTree.parse(MAIN / "res/values/smart_folder_strings.xml")
        declared = {
            (node.tag, node.attrib["name"])
            for node in labels.getroot()
            if node.tag in {"string", "plurals"}
        }
        references = set()
        pattern = re.compile(r"\bR\.(string|plurals)\.(\w+)")
        for source in (MAIN / "java").rglob("*.kt"):
            references.update(pattern.findall(source.read_text(encoding="utf-8")))
        self.assertEqual([], sorted(declared - references))
