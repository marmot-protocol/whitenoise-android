"""Exercise the touched-function KDoc gate on small git fixtures."""
from collections import Counter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

from scripts.check_kdoc_coverage import kotlin_functions, main, python_functions, report
from scripts.check_oversized_growth import functions

RAW = '"' * 3


class FunctionScannerTest(unittest.TestCase):
    """Find functions, their line spans and their documentation."""

    def test_kotlin_kdoc_above_annotations_counts(self):
        """KDoc above an annotation still documents the function, whose span starts at the annotation."""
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
        self.assertEqual(kotlin_functions(source), [('documented', 3, 6, True), ('plain', 9, 10, False)])

    def test_kotlin_block_comment_is_not_kdoc(self):
        """A plain `/* */` block does not count."""
        self.assertEqual(kotlin_functions('/* Not KDoc. */\nfun a() = Unit\n'), [('a', 2, 2, False)])
        self.assertEqual(kotlin_functions('/**\n * Yes.\n */\nfun a() = Unit\n'), [('a', 4, 4, True)])

    def test_kotlin_line_comment_mentioning_kdoc_is_not_kdoc(self):
        """A `/**` inside a `//` comment does not document the function below it."""
        self.assertEqual(kotlin_functions('// see /** fake */\nfun a() {}\n'), [('a', 2, 2, False)])

    def test_kotlin_label_reference_is_not_an_annotation(self):
        """`this@Outer.call()` ending the previous member does not start the next function's span."""
        source = (
            'class Outer {\n'
            '    fun first() = this@Outer.run(block)\n'
            '\n'
            '    suspend fun second() = super@Outer.toString()\n'
            '    fun third() = 3\n'
            '}\n'
        )
        self.assertEqual(kotlin_functions(source),
                         [('first', 2, 2, False), ('second', 4, 4, False), ('third', 5, 5, False)])

    def test_kotlin_extension_generic_and_backticked_names(self):
        """Receivers, type parameters and backticked test names are recognised."""
        source = 'fun <T> List<T>.second(): T = this[1]\nfun `reads a name`() {}\n'
        self.assertEqual([name for name, *_ in kotlin_functions(source)], ['second', 'reads a name'])

    def test_kotlin_nested_type_parameters_and_function_type_receivers(self):
        """Nested generics, function-type receivers and generic receivers give the real name."""
        source = (
            'private fun <T : Enum<T>> FontChoiceRows(values: List<T>) {\n'
            '    show(values)\n'
            '}\n'
            'fun (() -> Unit).unlessDictationOwnsDraft(owns: Boolean): () -> Unit =\n'
            '    if (owns) ({}) else this\n'
            'fun Result<List<LinkedDevice>>.declineNeedsConsent(): Boolean =\n'
            '    isSuccess\n'
            'val anonymous = fun(x: Int): Int { return twice(x) }\n'
        )
        self.assertEqual(kotlin_functions(source), [
            ('FontChoiceRows', 1, 3, False),
            ('unlessDictationOwnsDraft', 4, 5, False),
            ('declineNeedsConsent', 6, 7, False),
        ])

    def test_kotlin_raw_string_fixtures_are_not_functions(self):
        """`fun` inside a raw string is text, and column-0 raw text does not end the function."""
        source = (
            '/** Documented test. */\n'
            '@Test\n'
            'fun parsesFixture() {\n'
            f'    val source = {RAW}\n'
            '        fun nested() {}\n'
            'fun trailing() = 1\n'
            f'{RAW}.trimIndent()\n'
            '    check(source)\n'
            '}\n'
        )
        self.assertEqual(kotlin_functions(source), [('parsesFixture', 2, 9, True)])

    def test_kotlin_kdoc_above_or_inside_a_multiline_annotation_block(self):
        """KDoc above a multi-line annotation, or between annotations and `fun`, documents the function."""
        source = (
            'class E {\n'
            '    /** f */\n'
            '    @Deprecated(\n'
            '        message = "old",\n'
            '    )\n'
            '    @get:JvmName("x") override fun f() = 1\n'
            '\n'
            '    @Composable\n'
            '    /** g */\n'
            '    internal fun g() = 2\n'
            '\n'
            '    @Suppress("x")\n'
            '    fun h() = 3\n'
            '}\n'
        )
        self.assertEqual(kotlin_functions(source), [('f', 3, 6, True), ('g', 8, 10, True), ('h', 12, 13, False)])

    def test_kotlin_members_without_bodies_end_at_their_signature(self):
        """Interface and abstract members count and do not run into the next member."""
        source = (
            'interface Repo {\n'
            '    fun read(id: String): Int\n'
            '    suspend fun write(\n'
            '        id: String,\n'
            '    ): List<Int>\n'
            '    fun close() { }\n'
            '}\n'
        )
        self.assertEqual(kotlin_functions(source), [
            ('read', 2, 2, False), ('write', 3, 5, False), ('close', 6, 6, False),
        ])

    def test_kotlin_member_without_body_does_not_take_the_next_default_body(self):
        """A bodyless interface method ends at its signature even when a default implementation follows."""
        source = (
            'interface Session {\n'
            '    /** Starts. */\n'
            '    fun start()\n'
            '\n'
            '    fun startWithAudio() = start()\n'
            '}\n'
        )
        self.assertEqual(kotlin_functions(source), [('start', 3, 3, True), ('startWithAudio', 5, 5, False)])

    def test_kotlin_infix_call_at_line_end_keeps_the_right_operand(self):
        """An expression body continues after a line that ends in an infix call such as `to`."""
        source = (
            'fun roster(): Pair<Set<String>, Set<String>> =\n'
            '    members.toSet() to\n'
            '        admins\n'
            '            .toSet()\n'
            '\n'
            'fun pair() = a to b\n'
            'fun next() = 1\n'
        )
        self.assertEqual(kotlin_functions(source), [
            ('roster', 1, 4, False), ('pair', 6, 6, False), ('next', 7, 7, False),
        ])

    def test_kotlin_scanner_finds_every_function_the_size_check_finds(self):
        """On a sample of tracked Kotlin files, the KDoc scanner misses no function check_oversized_growth finds."""
        try:
            tracked = subprocess.check_output(['git', 'ls-files', '*.kt'], text=True, stderr=subprocess.DEVNULL).split()
        except (OSError, subprocess.CalledProcessError):
            self.skipTest('not in a git checkout')
        for path in tracked[::50]:
            source = Path(path).read_text(encoding='utf-8')
            sized = Counter(function.key.rsplit('.', 1)[-1].strip('`') for function in functions(source))
            scanned = Counter(name for name, *_ in kotlin_functions(source))
            self.assertEqual(sized - scanned, Counter(), path)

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

    def test_editing_a_raw_string_fixture_counts_only_the_test(self):
        """An edit inside a raw-string fixture touches the documented test, not the fixture text."""
        fixture = (
            '/** Documented test. */\n'
            'fun parsesFixture() {\n'
            f'    val source = {RAW}\n'
            '        fun trailing() = 1\n'
            f'    {RAW}\n'
            '}\n'
        )
        self.write('app/F.kt', fixture)
        self.base = self.commit()
        self.write('app/F.kt', fixture.replace('trailing() = 1', 'trailing() = 2'))
        self.commit()
        self.assertEqual(self.run_main(), 0)

    def test_edit_below_column_zero_raw_text_counts_the_function(self):
        """Raw-string text at column 0 does not end the function, so an edit below it still counts."""
        before = f'fun undocumented() {{\n    val text = {RAW}\nraw\n{RAW}\n    one(text)\n}}\n'
        self.write('app/R.kt', before)
        self.base = self.commit()
        self.write('app/R.kt', before.replace('one(text)', 'two(text)'))
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_annotation_only_edit_counts_the_function(self):
        """Changing only the annotation above an undocumented function counts that function."""
        self.write('app/C.kt', '@Deprecated("x")\nfun c() = 1\n')
        self.base = self.commit()
        self.write('app/C.kt', '@Deprecated("y")\nfun c() = 1\n')
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_kdoc_above_a_multiline_annotation_documents_the_function(self):
        """A body edit of a function whose KDoc sits above a multi-line annotation passes."""
        before = '/** f */\n@Deprecated(\n    message = "old",\n)\nfun f() {\n    one()\n}\n'
        self.write('app/E.kt', before)
        self.base = self.commit()
        self.write('app/E.kt', before.replace('one()', 'two()'))
        self.commit()
        self.assertEqual(self.run_main(), 0)

    def test_editing_a_default_method_does_not_count_the_bodyless_one_above(self):
        """Editing a default implementation counts it alone, so three documented edits of four fail."""
        documented = ''.join(f'/** d{i} */\nfun d{i}() {{\n    one()\n}}\n' for i in range(3))
        before = documented + 'interface S {\n    /** Starts. */\n    fun start()\n\n    fun again() = start()\n}\n'
        self.write('app/S.kt', before)
        self.base = self.commit()
        self.write('app/S.kt', before.replace('one()', 'two()').replace('= start()', '= start().also { }'))
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_editing_the_right_operand_of_an_infix_call_counts_the_local_function(self):
        """An edit below a line ending in `to` counts the local function as well as the one around it."""
        before = (
            '/** Outer. */\n'
            'fun outer() {\n'
            '    fun roster(): Pair<Set<String>, Set<String>> =\n'
            '        members.toSet() to\n'
            '            admins.toSet()\n'
            '    use(roster())\n'
            '}\n'
        )
        self.write('app/P.kt', before)
        self.base = self.commit()
        self.write('app/P.kt', before.replace('admins.toSet()', 'admins.toList().toSet()'))
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_deleting_a_whole_function_counts_neither_neighbour(self):
        """Deleting one of two adjacent one-line functions touches no function."""
        self.write('app/D.kt', 'fun a() = 1\nfun b() = 2\nfun c() = 3\n')
        self.base = self.commit()
        self.write('app/D.kt', 'fun a() = 1\nfun c() = 3\n')
        self.commit()
        with mock.patch('sys.stdout') as out:
            self.assertEqual(main(['--base', self.base]), 0)
        self.assertIn('No touched functions', ''.join(call.args[0] for call in out.write.call_args_list))

    def test_deleting_lines_inside_a_function_counts_it(self):
        """A pure deletion inside a body touches that function."""
        self.write('app/A.kt', 'fun untouched() {\n    one()\n}\n\nfun edited() {\n}\n')
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_deleting_the_last_lines_of_a_python_function_counts_it(self):
        """Lines removed from the end of a Python body touch that function, not a removed sibling."""
        self.write('app/p.py', 'def kept():\n    one()\n    two()\n\n\ndef other():\n    """Doc."""\n    three()\n')
        self.base = self.commit()
        self.write('app/p.py', 'def kept():\n    one()\n\n\ndef other():\n    """Doc."""\n    three()\n')
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_deleting_a_python_function_after_another_counts_neither(self):
        """Removing a whole top-level function does not touch the function above it."""
        self.write('app/p.py', 'def kept():\n    one()\ndef gone():\n    two()\n')
        self.base = self.commit()
        self.write('app/p.py', 'def kept():\n    one()\n')
        self.commit()
        with mock.patch('sys.stdout') as out:
            self.assertEqual(main(['--base', self.base]), 0)
        self.assertIn('No touched functions', ''.join(call.args[0] for call in out.write.call_args_list))

    def test_deleting_a_python_function_tail_with_the_next_function_counts_the_survivor(self):
        """One deletion hunk that ends a body and removes the following function still touches the survivor."""
        self.write('app/p.py', 'def kept():\n    one()\n    two()\ndef gone():\n    three()\n')
        self.base = self.commit()
        self.write('app/p.py', 'def kept():\n    one()\n')
        self.commit()
        self.assertEqual(self.run_main(), 1)

    def test_an_added_line_that_looks_like_a_file_header_keeps_the_file(self):
        """An added `++ b/...` line shows as `+++ b/...` in the diff and must not move later hunks to that path."""
        self.write('app/A.kt', f'val fixture = {RAW}\n++ b/fake.kt\n{RAW}\n\n'
                   'fun untouched() {\n    one()\n}\n\nfun edited() {\n    three()\n}\n')
        self.commit()
        with mock.patch('sys.stdout') as out:
            self.assertEqual(main(['--base', self.base]), 1)
        self.assertIn('app/A.kt:9 edited', ''.join(call.args[0] for call in out.write.call_args_list))

    def test_paths_with_spaces_are_checked(self):
        """git ends a `+++` path that has a space with a tab; the path is still read."""
        self.write('app/with space/S.kt', 'fun spaced() = 1\n')
        self.commit()
        with mock.patch('sys.stdout') as out:
            self.assertEqual(main(['--base', self.base]), 1)
        self.assertIn('app/with space/S.kt:1 spaced', ''.join(call.args[0] for call in out.write.call_args_list))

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
