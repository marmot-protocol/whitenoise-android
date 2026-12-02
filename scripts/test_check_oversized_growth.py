"""Exercise the oversized file and function growth check on small Kotlin fixtures."""
from pathlib import Path
import unittest

from scripts.check_oversized_growth import FILE_BUDGET, FUNCTION_BUDGET, functions, growth

ROOT = Path(__file__).resolve().parents[1]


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
            {'Outer.run', 'Outer.run.step', 'Outer.Companion.make', 'run', 'run#2'},
        )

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
        self.assertEqual(lengths(source), {'composite': 5, 'short': 1})

    def test_suspend_function_types_in_return_types_keep_the_body(self):
        source = 'fun make(): suspend () -> Unit {\n    return {}\n}\n'
        self.assertEqual(lengths(source), {'make': 3})

    def test_real_sources_parse(self):
        screen = ROOT / 'app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt'
        found = lengths(screen.read_text(encoding='utf-8'))
        self.assertGreater(found['ConversationScreen'], FUNCTION_BUDGET)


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


if __name__ == '__main__':
    unittest.main()
