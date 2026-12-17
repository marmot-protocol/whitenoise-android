"""Keep the Gradle-free sentence case check in step with SentenceCaseStringsTest."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest import mock

from scripts.check_sentence_case_strings import SENTENCE_TEST, main, rules_from, title_case_words

ROOT = Path(__file__).resolve().parent.parent
EXAMPLE = re.compile(
    r'assertEquals\(\s*(?:listOf\((?P<words>[^)]*)\)|emptyList<String>\(\))\s*,\s*'
    r'titleCaseWords\(\s*"(?P<text>(?:[^"\\]|\\.)*)"\s*,?\s*\)\s*,?\s*\)', re.S)


def kotlin_examples(source):
    """Return (text, expected words) for each `assertEquals(..., titleCaseWords(...))` in the Kotlin test."""
    return [(match['text'], re.findall(r'"([^"]*)"', match['words'] or '')) for match in EXAMPLE.finditer(source)]


class KotlinParityTest(unittest.TestCase):
    """The Python copy gives the Kotlin test's answers."""

    def setUp(self):
        """Read the committed Kotlin test."""
        self.source = (ROOT / SENTENCE_TEST).read_text(encoding='utf-8')
        self.rules = rules_from(self.source)

    def test_rules_are_read_from_the_kotlin_test(self):
        """Allow-lists and the label length come from the test, not from a second copy."""
        self.assertIn('White', self.rules['nouns'])
        self.assertTrue(self.rules['allowed'])
        self.assertGreater(self.rules['max'], 0)

    def test_kotlin_examples_give_the_same_words(self):
        """Every example the Kotlin test asserts gives the same words here."""
        examples = kotlin_examples(self.source)
        self.assertGreaterEqual(len(examples), 10, 'the example parser no longer finds the Kotlin assertions')
        for text, expected in examples:
            with self.subTest(text=text):
                self.assertEqual(title_case_words(text, self.rules), expected)

    def test_comments_inside_an_allow_list_add_nothing(self):
        """Quoted words in comments inside PROPER_NOUNS stay out of the allow-list, as in Kotlin."""
        commented = self.source.replace(
            'setOf(\n                "Amber",',
            'setOf(\n                // "Camera" (stays lowercase)\n                /* "Photo" */\n                "Amber",', 1)
        self.assertNotEqual(commented, self.source, 'PROPER_NOUNS no longer starts with "Amber"')
        rules = rules_from(commented)
        self.assertEqual(rules['nouns'], self.rules['nouns'])
        self.assertNotIn('Camera', rules['nouns'])
        self.assertEqual(title_case_words('Edit Camera', rules), ['Camera'])

    def test_missing_rules_are_an_error(self):
        """A renamed allow-list fails loudly instead of allowing everything."""
        with self.assertRaises(ValueError):
            rules_from(self.source.replace('PROPER_NOUNS', 'NOUNS'))


class BaseComparisonTest(unittest.TestCase):
    """With --base, only new or changed strings fail."""

    def setUp(self):
        """Create a repository holding the real Kotlin test and one existing title-case string."""
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.previous = os.getcwd()
        os.chdir(self.root)
        self.git('init', '-q')
        self.write(SENTENCE_TEST, (ROOT / SENTENCE_TEST).read_text(encoding='utf-8'))
        self.strings({'old_label': 'Old Label', 'fine': 'Edit folder'})
        self.base = self.commit()

    def tearDown(self):
        """Leave the fixture repository."""
        os.chdir(self.previous)
        self.directory.cleanup()

    def git(self, *args):
        """Run git quietly inside the fixture."""
        subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@t', '-c', 'commit.gpgsign=false', *args],
                       check=True, capture_output=True)

    def write(self, path, text):
        """Write a fixture file."""
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding='utf-8')

    def strings(self, values):
        """Write the English strings file."""
        rows = ''.join(f'    <string name="{name}">{text}</string>\n' for name, text in values.items())
        self.write('app/src/main/res/values/strings.xml', f'<resources>\n{rows}</resources>\n')

    def commit(self):
        """Commit everything and return the commit id."""
        self.git('add', '-A')
        self.git('commit', '-q', '-m', 'c')
        return subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()

    def run_main(self, *args):
        """Run the check and return its exit code and output."""
        with mock.patch('sys.stdout') as out:
            code = main(list(args))
        return code, ''.join(call.args[0] for call in out.write.call_args_list)

    def test_existing_violation_does_not_block_with_base(self):
        """A violation already on the base is reported but passes."""
        self.strings({'old_label': 'Old Label', 'fine': 'Edit folder', 'new_ok': 'Add a chat'})
        self.commit()
        code, output = self.run_main('--base', self.base)
        self.assertEqual(code, 0)
        self.assertIn('old_label', output)

    def test_new_or_changed_violation_fails(self):
        """A new title-case string, or an edit that keeps title case, fails."""
        self.strings({'old_label': 'Older Label', 'fine': 'Edit Folder'})
        self.commit()
        code, output = self.run_main('--base', self.base)
        self.assertEqual(code, 1)
        self.assertIn('fine: "Edit Folder" (Folder)', output)
        self.assertIn('old_label', output.split('sentence case for')[1])

    def test_without_base_every_violation_fails(self):
        """Without --base it matches the Kotlin test and fails on any violation."""
        self.assertEqual(self.run_main()[0], 1)


if __name__ == '__main__':
    unittest.main()
