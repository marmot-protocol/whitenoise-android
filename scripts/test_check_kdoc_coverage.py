"""Exercise the touched-function KDoc gate on small git fixtures."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

from scripts.check_kdoc_coverage import has_kdoc, kotlin_functions, main, python_functions, report


class FunctionScannerTest(unittest.TestCase):
    """Find functions, their line spans and their documentation."""

    def test_kotlin_kdoc_above_annotations_counts(self):
        """KDoc above an annotation still documents the function."""
        source = (
            'class A {\n'
            '    /** Documented. */\n'
            '    @Test\n'
            '    fun documented() {\n'
            '        call()\n'
            '    }\n'
            '\n'
            '    // A line comment is not KDoc.\n'
            '    private suspend fun plain(): Int =\n'
            '        1\n'
            '}\n'
        )
        self.assertEqual(kotlin_functions(source), [('documented', 4, 6, True), ('plain', 9, 10, False)])

    def test_kotlin_block_comment_is_not_kdoc(self):
        """A plain `/* */` block does not count."""
        lines = ['/* Not KDoc. */', 'fun a() = Unit']
        self.assertFalse(has_kdoc(lines, 1))
        self.assertTrue(has_kdoc(['/**', ' * Yes.', ' */', 'fun a() = Unit'], 3))

    def test_kotlin_extension_generic_and_backticked_names(self):
        """Receivers, type parameters and backticked test names are recognised."""
        source = 'fun <T> List<T>.second(): T = this[1]\nfun `reads a name`() {}\n'
        self.assertEqual([name for name, *_ in kotlin_functions(source)], ['second', 'reads a name'])

    def test_python_decorators_start_the_span_and_docstrings_count(self):
        """Decorator lines belong to the function; docstrings document it."""
        source = '@decorator\ndef a():\n    """Doc."""\n\n\ndef b():\n    return 1\n'
        self.assertEqual(python_functions(source), [('a', 1, 3, True), ('b', 6, 7, False)])
        self.assertIsNone(python_functions('def broken(:\n'))


class ReportTest(unittest.TestCase):
    """Apply the 80% gate."""

    def test_gate_is_inclusive_and_empty_changes_pass(self):
        """Exactly 80% passes, below fails, and no functions passes."""
        self.assertTrue(report(5, ['a:1 x'])[0])
        self.assertFalse(report(4, ['a:1 x'])[0])
        self.assertEqual(report(0, []), (True, 'No touched functions to check'))


class GitDiffTest(unittest.TestCase):
    """Count only functions the change touches."""

    def setUp(self):
        """Create a repository with one base commit."""
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.previous = os.getcwd()
        os.chdir(self.root)
        self.git('init', '-q')
        self.write('app/A.kt', 'fun untouched() {\n    one()\n}\n\nfun edited() {\n    two()\n}\n')
        self.base = self.commit()

    def tearDown(self):
        """Leave the fixture repository."""
        os.chdir(self.previous)
        self.directory.cleanup()

    def git(self, *args):
        """Run git quietly inside the fixture."""
        subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@t', '-c', 'commit.gpgsign=false', *args], check=True,
                       capture_output=True)

    def write(self, path, text):
        """Write a fixture file."""
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)

    def commit(self):
        """Commit everything and return the commit id."""
        self.git('add', '-A')
        self.git('commit', '-q', '-m', 'c')
        return subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()

    def run_main(self):
        """Run the check against the fixture base and return its exit code."""
        with open(os.devnull, 'w') as sink, mock.patch('sys.stdout', sink):
            return main(['--base', self.base])

    def test_editing_an_undocumented_function_fails(self):
        """One touched function without KDoc is 0%."""
        self.write('app/A.kt', 'fun untouched() {\n    one()\n}\n\nfun edited() {\n    three()\n}\n')
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_documenting_the_touched_function_passes(self):
        """Adding KDoc to the edited function satisfies the gate."""
        self.write('app/A.kt', 'fun untouched() {\n    one()\n}\n\n/** Edited. */\nfun edited() {\n    three()\n}\n')
        self.commit()
        self.assertEqual(self.run_main(), 0)

    def test_generated_build_and_other_files_are_ignored(self):
        """Generated sources, build outputs and non-source files are not counted."""
        self.write('app/build/generated/B.kt', 'fun generated() {}\n')
        self.write('docs/x.md', 'fun not_code() {}\n')
        self.commit()
        self.assertEqual(self.run_main(), 0)

    def test_unparsable_python_is_an_error(self):
        """A Python file that does not parse cannot be judged."""
        self.write('scripts/bad.py', 'def broken(:\n')
        self.commit()
        with open(os.devnull, 'w') as sink, mock.patch('sys.stderr', sink):
            self.assertEqual(self.run_main(), 2)


if __name__ == '__main__':
    unittest.main()
