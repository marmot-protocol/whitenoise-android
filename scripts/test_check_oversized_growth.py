"""Exercise the oversized file and function growth check on small Kotlin fixtures."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

from scripts.check_oversized_growth import FILE_BUDGET, FUNCTION_BUDGET, change_growth, comparison_base, functions, growth, main


def long_function(name: str, statements: int, indent: str = '') -> str:
    body = ''.join(f'{indent}    call{i}()\n' for i in range(statements))
    return f'{indent}fun {name}() {{\n{body}{indent}}}\n'


def lengths(source: str) -> dict[str, int]:
    return {f.key: f.code_lines for f in functions(source)}


class FunctionScannerTest(unittest.TestCase):
    def test_block_body_counts_code_lines_only(self):
        source = 'fun a() {\n    // note\n\n    /* block\n       comment */\n    x()\n}\n'
        self.assertEqual(lengths(source), {'a': 3})

    def test_braces_in_strings_chars_and_templates_do_not_end_a_body(self):
        source = (
            'fun a() {\n'
            '    val s = "} ${map["}"]} {"\n'
            "    val c = '}'\n"
            '    val raw = """\n        }\n        ${ if (x) "{" else "}" }\n    """\n'
            '    y()\n'
            '}\n'
            'fun b() {}\n'
        )
        self.assertEqual(lengths(source), {'a': 9, 'b': 1})

    def test_members_local_functions_and_overloads_have_distinct_keys(self):
        source = (
            'class Outer {\n'
            '    fun run() {\n'
            '        fun step() {\n            go()\n        }\n'
            '        step()\n'
            '    }\n'
            '    companion object {\n        fun make() = Outer()\n    }\n'
            '}\n'
            'fun <T> List<T>.run(x: Int) {\n    go()\n}\n'
            'fun run(): Int = 1\n'
        )
        self.assertEqual(
            set(lengths(source)),
            {'Outer.run', 'Outer.run.step', 'Outer.Companion.make', 'List.run', 'run'},
        )

    def test_function_type_receivers_and_annotated_type_arguments_keep_the_function(self):
        source = (
            'fun (() -> Unit).wrapped() {\n    this()\n}\n'
            'fun ((Int) -> Unit).wrapped() {\n    this(1)\n}\n'
            'fun labels(): List<@Marker String> = listOf("hi")\n'
            'fun sources(): Map<String, out @Marker Any> = mapOf()\n'
        )
        self.assertEqual(
            lengths(source),
            {'(()->Unit).wrapped': 3, '((Int)->Unit).wrapped': 3, 'labels': 1, 'sources': 1},
        )

    def test_vararg_is_part_of_the_signature(self):
        source = 'fun log(vararg values: String) {}\nfun log(values: String) {}\n'
        self.assertEqual([f.signature for f in functions(source)], [('vararg String',), ('String',)])

    def test_a_single_dollar_in_a_multi_dollar_string_is_literal(self):
        source = 'val marker = $$"""A shell variable starts with ${"""\nfun after() {\n    go()\n}\n'
        self.assertEqual(lengths(source), {'after': 3})

    def test_abstract_functions_and_class_literals_are_skipped(self):
        source = (
            'interface Api {\n    fun load(): Int\n    suspend fun save(value: Int)\n}\n'
            'fun kind() = Api::class\n'
            'fun interface Callback {\n    fun call()\n}\n'
        )
        self.assertEqual(lengths(source), {'kind': 1})

    def test_expression_body_ends_at_a_line_that_does_not_continue_it(self):
        source = (
            'fun composite(): Int =\n'
            '    remember(key) {\n        compute()\n    }\n'
            '        .plus(1)\n'
            'val after = 2\n'
            'fun short() = 1\n'
            'call()\n'
        )
        self.assertEqual(lengths(source), {'composite': 4, 'short': 1})

    def test_suspend_function_types_in_return_types_keep_the_body(self):
        source = 'fun make(): suspend () -> Unit {\n    return {}\n}\n'
        self.assertEqual(lengths(source), {'make': 3})

    def test_size_is_the_body_without_the_parameter_list(self):
        params = ''.join(f'    p{i}: Int,\n' for i in range(20))
        source = f'fun many(\n{params}) {{\n    go()\n}}\n'
        self.assertEqual(lengths(source), {'many': 3})

    def test_casts_and_not_null_assertions_end_an_expression_body(self):
        source = 'fun a(v: Any) = v as List<String>\nfun b(v: Int?) = v!!\nfun c() {\n    go()\n}\n'
        self.assertEqual(lengths(source), {'a': 1, 'b': 1, 'c': 3})

    def test_infix_call_at_line_end_keeps_the_right_operand(self):
        """A newline after an infix call continues the expression body onto the next line."""
        source = (
            'fun roster() =\n    members to\n        admins\n            .toSet()\n'
            'fun shifted() = a shl b\nfun next() {\n    go()\n}\n'
        )
        self.assertEqual(lengths(source), {'roster': 3, 'shifted': 1, 'next': 3})

    def test_bodyless_member_does_not_take_the_next_body(self):
        """A member without a body ends at its signature instead of reaching the next member's body."""
        source = 'interface S {\n    fun start()\n    fun again() = start()\n    fun stop()\n    @Deprecated("x") fun old() {\n        go()\n    }\n}\n'
        self.assertEqual(lengths(source), {'S.again': 1, 'S.old': 3})

    def test_postfix_increment_ends_the_operand_before_an_infix_call(self):
        """In `x++ to value` the name after `to` is an operand, so the body ends on its line."""
        source = 'fun pair(value: Int) = x++ to value\nfun next() = 1\nfun bump() = listOf(++count)\n'
        self.assertEqual(lengths(source), {'pair': 1, 'next': 1, 'bump': 1})

    def test_prefix_increment_after_an_infix_call_does_not_take_the_next_function(self):
        """In `0 to ++count` the `++` follows the infix call `to`, so it is a prefix and the body ends on its line."""
        source = 'fun pair() = 0 to ++count\nfun next() = 1\n'
        self.assertEqual(lengths(source), {'pair': 1, 'next': 1})

    def test_annotated_function_return_types_keep_the_body(self):
        source = 'fun slot(): @Composable () -> Unit = {\n    Text()\n}\n'
        self.assertEqual(lengths(source), {'slot': 3})


class GrowthTest(unittest.TestCase):
    def test_a_long_function_may_shrink_or_stay_but_not_grow(self):
        base = long_function('big', FUNCTION_BUDGET + 5)
        self.assertEqual(growth('A.kt', base, base), [])
        self.assertEqual(growth('A.kt', base, long_function('big', FUNCTION_BUDGET)), [])
        problems = growth('A.kt', base, long_function('big', FUNCTION_BUDGET + 6))
        self.assertEqual(len(problems), 1)
        self.assertIn('big is over 60 code lines and grew', problems[0])

    def test_a_function_within_budget_may_grow(self):
        base = long_function('small', 10)
        self.assertEqual(growth('A.kt', base, long_function('small', FUNCTION_BUDGET + 10)), [])

    def test_a_renamed_function_is_left_to_detekt(self):
        base = long_function('big', FUNCTION_BUDGET + 5)
        self.assertEqual(growth('A.kt', base, long_function('renamed', FUNCTION_BUDGET + 9)), [])

    def test_comments_and_blank_lines_do_not_count_as_growth(self):
        base = long_function('big', FUNCTION_BUDGET + 5)
        head = base.replace('    call1()\n', '    // why this call matters\n\n    call1()\n')
        self.assertEqual(growth('A.kt', base, head), [])

    def test_an_oversized_file_may_shrink_but_not_grow(self):
        base = 'val x = 1\n' * (FILE_BUDGET + 1)
        self.assertEqual(growth('A.kt', base, base), [])
        self.assertEqual(growth('A.kt', base, 'val x = 1\n' * FILE_BUDGET), [])
        problems = growth('A.kt', base, base + 'val y = 2\n')
        self.assertEqual(len(problems), 1)
        self.assertIn(f'over {FILE_BUDGET} lines and grew from {FILE_BUDGET + 1} to {FILE_BUDGET + 2}', problems[0])

    def test_a_file_within_budget_may_grow_to_the_budget(self):
        base = 'val x = 1\n' * 10
        self.assertEqual(growth('A.kt', base, 'val x = 1\n' * FILE_BUDGET), [])

    def test_an_unbaselined_file_crossing_the_budget_or_added_over_budget_fails(self):
        base = 'val x = 1\n' * (FILE_BUDGET - 5)
        crossed = 'val x = 1\n' * (FILE_BUDGET + 1)
        problems = growth('app/src/main/java/dev/A.kt', base, crossed, baseline={})
        self.assertEqual(len(problems), 1)
        self.assertIn(f'limit {FILE_BUDGET}', problems[0])
        self.assertIn('SourceFileSizeBaseline.kt', problems[0])

        added = change_growth([(None, 'app/src/main/java/dev/New.kt', '', crossed)], baseline={})
        self.assertEqual(len(added), 1)
        self.assertIn('new file', added[0])
        self.assertIn(f'limit {FILE_BUDGET}', added[0])

        already_over_unbaselined = growth('app/src/main/java/dev/Legacy.kt', crossed, crossed, baseline={})
        self.assertEqual(len(already_over_unbaselined), 1)
        self.assertIn('no SourceFileSizeBaseline.kt entry', already_over_unbaselined[0])

        baselined_ok = growth('app/src/main/java/dev/Legacy.kt', crossed, crossed, baseline={'dev/Legacy.kt': FILE_BUDGET + 1})
        self.assertEqual(baselined_ok, [])

    def test_a_function_moved_to_a_new_file_may_not_grow(self):
        base = long_function('big', FUNCTION_BUDGET + 5)
        moved = [('A.kt', 'A.kt', base, ''), (None, 'B.kt', '', long_function('big', FUNCTION_BUDGET + 6))]
        self.assertEqual(len(change_growth(moved)), 1)
        moved = [('A.kt', 'A.kt', base, ''), (None, 'B.kt', '', base)]
        self.assertEqual(change_growth(moved), [])

    def test_overloads_are_matched_by_parameter_types(self):
        def overload(param: str, statements: int) -> str:
            body = ''.join(f'    call{i}()\n' for i in range(statements))
            return f'fun render(value: {param}) {{\n{body}}}\n'

        base = overload('Int', FUNCTION_BUDGET + 10) + overload('String', FUNCTION_BUDGET + 30)
        reordered = overload('String', FUNCTION_BUDGET + 30) + overload('Int', FUNCTION_BUDGET + 10)
        self.assertEqual(growth('A.kt', base, reordered), [])
        grown = overload('String', FUNCTION_BUDGET + 31) + overload('Int', FUNCTION_BUDGET + 10)
        self.assertEqual(len(growth('A.kt', base, grown)), 1)
        moved = [
            ('A.kt', 'A.kt', overload('Int', FUNCTION_BUDGET + 10), ''),
            ('B.kt', 'B.kt', overload('String', FUNCTION_BUDGET + 30), overload('Int', FUNCTION_BUDGET + 10)),
            (None, 'C.kt', '', overload('String', FUNCTION_BUDGET + 30)),
        ]
        self.assertEqual(change_growth(moved), [])
        destination = overload('String', FUNCTION_BUDGET - 40)
        into_overload = [
            ('A.kt', 'A.kt', overload('Int', FUNCTION_BUDGET + 30), ''),
            ('B.kt', 'B.kt', destination, destination + overload('Int', FUNCTION_BUDGET + 30)),
        ]
        self.assertEqual(change_growth(into_overload), [])
        into_overload[1] = ('B.kt', 'B.kt', destination, destination + overload('Int', FUNCTION_BUDGET + 31))
        self.assertEqual(len(change_growth(into_overload)), 1)

    def test_a_helper_that_stays_in_its_file_is_compared_in_place(self):
        a, b = long_function('helper', FUNCTION_BUDGET + 16), long_function('helper', FUNCTION_BUDGET + 6)
        shrunk = long_function('helper', FUNCTION_BUDGET + 5)
        adopted = [('A.kt', 'A.kt', a, shrunk), ('B.kt', 'B.kt', b, a)]
        self.assertEqual(len(change_growth(adopted)), 1)

    def test_a_same_named_function_that_stays_in_another_file_is_not_a_baseline(self):
        def rows(param: str, statements: int) -> str:
            return long_function('renderRows', statements).replace('renderRows()', f'renderRows(rows: {param})')

        other = rows('Collection<Row>', FUNCTION_BUDGET + 10)
        widened = [
            ('A.kt', 'A.kt', rows('List<Row>', FUNCTION_BUDGET + 30), rows('Collection<Row>', FUNCTION_BUDGET + 30)),
            ('B.kt', 'B.kt', other, other + '\nval touched = 1\n'),
        ]
        self.assertEqual(change_growth(widened), [])

    def test_a_forwarding_shim_does_not_hide_growth_of_the_implementation(self):
        base = long_function('put', FUNCTION_BUDGET + 5).replace('put()', 'put(key: String)')
        implementation = long_function('put', FUNCTION_BUDGET + 6).replace('put()', 'put(key: String, ttl: Int)')
        shim = 'fun put(key: String) {\n    put(key, 0)\n}\n'
        self.assertEqual(len(growth('A.kt', base, shim + implementation)), 1)
        short = 'fun put(id: Int) {\n    go()\n}\n'
        tagged = long_function('put', FUNCTION_BUDGET + 6).replace('put()', 'put(key: String, tag: String)')
        head = tagged + short.replace('id: Int', 'id: Int, tag: String')
        self.assertEqual(len(growth('A.kt', base + short, head)), 1)

    def test_a_new_overload_does_not_hide_growth_of_the_extended_function(self):
        base = long_function('big', FUNCTION_BUDGET + 5)
        extended = long_function('big', FUNCTION_BUDGET + 6).replace('big()', 'big(extra: Int)')
        overload = 'fun big(name: String) {\n    go()\n}\n'
        self.assertEqual(len(growth('A.kt', base, extended + overload)), 1)

    def test_a_function_whose_parameters_change_is_still_compared(self):
        base = long_function('big', FUNCTION_BUDGET + 5)
        head = long_function('big', FUNCTION_BUDGET + 6).replace('big()', 'big(extra: Int)')
        self.assertEqual(len(growth('A.kt', base, head)), 1)

    def test_a_member_moved_to_an_extension_may_not_grow(self):
        member = 'class Controller {\n' + long_function('render', FUNCTION_BUDGET + 5, '    ') + '}\n'
        extension = long_function('render', FUNCTION_BUDGET + 6).replace('fun render', 'fun Controller.render')
        moved = [('A.kt', 'A.kt', member, 'class Controller\n'), (None, 'B.kt', '', extension)]
        self.assertEqual(len(change_growth(moved)), 1)

    def test_a_renamed_file_is_compared_with_its_old_version(self):
        base = long_function('big', FUNCTION_BUDGET + 5)
        renamed = [('A.kt', 'B.kt', base, long_function('big', FUNCTION_BUDGET + 6))]
        self.assertEqual(len(change_growth(renamed)), 1)


class MainTest(unittest.TestCase):
    def test_reads_the_base_from_git_and_follows_renames(self):
        with tempfile.TemporaryDirectory() as repo:
            def git(*args):
                subprocess.run(['git', '-C', repo, *args], check=True, capture_output=True)

            source = Path(repo, 'app/src/main/java/A.kt')
            source.parent.mkdir(parents=True)
            source.write_text(long_function('big', FUNCTION_BUDGET + 5))
            git('init', '-q')
            git('add', '.')
            git('-c', 'user.name=t', '-c', 'user.email=t@t', '-c', 'commit.gpgsign=false', 'commit', '-qm', 'base')
            git('mv', 'app/src/main/java/A.kt', 'app/src/main/java/B.kt')
            Path(repo, 'app/src/main/java/B.kt').write_text(long_function('big', FUNCTION_BUDGET + 6))
            cwd = os.getcwd()
            os.chdir(repo)
            try:
                with mock.patch('sys.stdout'):
                    self.assertEqual(main(['--base', 'HEAD']), 1)
                    Path(repo, 'app/src/main/java/B.kt').write_text(long_function('big', FUNCTION_BUDGET + 4))
                    self.assertEqual(main(['--base', 'HEAD']), 0)
            finally:
                os.chdir(cwd)

    def test_main_rejects_unbaselined_file_crossing_budget_against_source_baseline(self):
        with tempfile.TemporaryDirectory() as repo:
            def git(*args):
                subprocess.run(['git', '-C', repo, *args], check=True, capture_output=True)

            source = Path(repo, 'app/src/main/java/dev/Holder.kt')
            source.parent.mkdir(parents=True)
            source.write_text('val x = 1\n' * (FILE_BUDGET - 10))
            baseline = Path(repo, 'app/src/test/java/dev/ipf/whitenoise/android/SourceFileSizeBaseline.kt')
            baseline.parent.mkdir(parents=True)
            baseline.write_text(
                'internal val sourceFileSizeBaseline: Map<String, Int> =\n'
                '    mapOf(\n'
                '        "dev/Other.kt" to 700,\n'
                '    )\n'
            )
            git('init', '-q')
            git('add', '.')
            git('-c', 'user.name=t', '-c', 'user.email=t@t', '-c', 'commit.gpgsign=false', 'commit', '-qm', 'base')
            source.write_text('val x = 1\n' * (FILE_BUDGET + 2))
            cwd = os.getcwd()
            os.chdir(repo)
            try:
                with mock.patch('sys.stdout'):
                    self.assertEqual(main(['--base', 'HEAD']), 1)
                    source.write_text('val x = 1\n' * FILE_BUDGET)
                    self.assertEqual(main(['--base', 'HEAD']), 0)
            finally:
                os.chdir(cwd)


    def test_a_release_into_master_is_compared_with_develop_but_a_hotfix_with_master(self):
        """Growth that landed on develop before the release is not the release's growth."""
        with tempfile.TemporaryDirectory() as repo:
            def git(*args):
                return subprocess.run(['git', '-C', repo, '-c', 'user.name=t', '-c', 'user.email=t@t',
                                       '-c', 'commit.gpgsign=false', *args],
                                      check=True, capture_output=True, text=True).stdout.strip()

            def write(name, size):
                path = Path(repo, 'app/src/main/java', name)
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(long_function(name[:-3].lower(), size))

            write('Big.kt', FUNCTION_BUDGET + 5)
            git('init', '-q', '-b', 'master')
            git('add', '.')
            git('commit', '-qm', 'shared')
            git('switch', '-qc', 'develop')
            write('Big.kt', FUNCTION_BUDGET + 9)  # grew on develop before the gate
            git('commit', '-qam', 'develop growth')
            git('switch', '-q', 'master')
            Path(repo, 'notes.txt').write_text('release prep')
            git('add', '.')
            git('commit', '-qm', 'previous release')
            master = git('rev-parse', 'HEAD')
            git('switch', '-qc', 'release', 'develop')
            git('merge', '-q', '--no-edit', 'master')
            cwd = os.getcwd()
            os.chdir(repo)
            try:
                with mock.patch('sys.stdout'):
                    self.assertEqual(main(['--base', master]), 1)
                    self.assertEqual(main(['--base', master, '--develop', 'develop']), 0)
                    write('Big.kt', FUNCTION_BUDGET + 10)  # growth new in the release still fails
                    self.assertEqual(main(['--base', master, '--develop', 'develop']), 1)
                    git('checkout', '-q', '--', '.')
                    # develop moves on and back-merges master: HEAD and develop now share two best
                    # merge bases, and the develop one must still be chosen.
                    git('switch', '-q', 'develop')
                    Path(repo, 'later.txt').write_text('later develop work')
                    git('add', '.')
                    git('commit', '-qm', 'later develop work')
                    git('merge', '-q', '--no-edit', master)
                    git('switch', '-q', 'release')
                    self.assertEqual(len(git('merge-base', '--all', 'HEAD', 'develop').split()), 2)
                    self.assertEqual(main(['--base', master, '--develop', 'develop']), 0)
                    git('switch', '-qc', 'hotfix', master)
                    self.assertEqual(comparison_base(master, 'develop'), master)
            finally:
                os.chdir(cwd)


if __name__ == '__main__':
    unittest.main()
