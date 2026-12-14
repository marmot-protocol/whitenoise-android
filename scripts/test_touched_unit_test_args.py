"""Tests for the PR precheck's touched unit-test class selection."""

import io
import tempfile
import textwrap
import unittest
from pathlib import Path

from scripts.touched_unit_test_args import ROOT, main, test_classes, touched_test_classes, unit_test_source

PACKAGE_DIR = 'app/src/test/java/dev/example'
SINGLE = textwrap.dedent('''\
    package dev.example

    import org.junit.Test

    class SingleTest {
        @Test
        fun works() = Unit
    }
''')
MULTI = textwrap.dedent('''\
    package dev.example

    import org.junit.Test

    private fun helper() = 1

    internal class FirstBehaviorTest {
        @Test fun first() = Unit
    }

    data class Fixture(val value: Int)

    @RunWith(RobolectricTestRunner::class)
    class SecondBehaviorTest {
        class Nested

        @Test
        fun second() = Unit
    }
''')
HELPER = textwrap.dedent('''\
    package dev.example

    class FakeClock {
        fun now() = 0L
    }
''')
ABSTRACT = textwrap.dedent('''\
    package dev.example

    import org.junit.Test

    abstract class ContractTest {
        @Test fun contract() = Unit
    }
''')


class TouchedUnitTestArgsTest(unittest.TestCase):
    def tree(self, files):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        for relative, text in files.items():
            (root / relative).parent.mkdir(parents=True, exist_ok=True)
            (root / relative).write_text(text)
        return root

    def test_source_sets_are_the_zapstore_unit_test_sets(self):
        self.assertTrue(unit_test_source(f'{PACKAGE_DIR}/SingleTest.kt'))
        self.assertTrue(unit_test_source('app/src/testZapstore/java/dev/example/SingleTest.kt'))
        for path in ('app/src/testPlay/java/dev/example/SingleTest.kt',
                     'app/src/androidTest/java/dev/example/SingleTest.kt',
                     'app/src/testSupport/kotlin/dev/example/SingleTest.kt',
                     'app/src/main/java/dev/example/SingleTest.kt',
                     'app/src/test/snapshots/single.png',
                     f'{PACKAGE_DIR}/SingleTest.java',
                     'fuzz/src/test/java/dev/example/SingleTest.kt'):
            self.assertFalse(unit_test_source(path), path)

    def test_every_top_level_test_class_is_selected_by_qualified_name(self):
        self.assertEqual(test_classes(SINGLE), ['dev.example.SingleTest'])
        self.assertEqual(test_classes(MULTI), ['dev.example.FirstBehaviorTest', 'dev.example.SecondBehaviorTest'])
        self.assertEqual(test_classes(SINGLE.replace('package dev.example\n', '')), ['SingleTest'])

    def test_helpers_and_abstract_classes_select_nothing(self):
        self.assertEqual(test_classes(HELPER), [])
        self.assertEqual(test_classes(ABSTRACT), [])

    def test_added_and_modified_files_run_while_deleted_and_foreign_files_do_not(self):
        root = self.tree({
            f'{PACKAGE_DIR}/SingleTest.kt': SINGLE,
            f'{PACKAGE_DIR}/Behaviors.kt': MULTI,
            f'{PACKAGE_DIR}/FakeClock.kt': HELPER,
            'app/src/testZapstore/java/dev/example/ZapstoreTest.kt': SINGLE.replace('SingleTest', 'ZapstoreTest'),
            'app/src/testPlay/java/dev/example/PlayTest.kt': SINGLE.replace('SingleTest', 'PlayTest'),
        })
        touched = [f'{PACKAGE_DIR}/SingleTest.kt', f'{PACKAGE_DIR}/Behaviors.kt', f'{PACKAGE_DIR}/FakeClock.kt',
                   f'{PACKAGE_DIR}/DeletedTest.kt', 'app/src/testZapstore/java/dev/example/ZapstoreTest.kt',
                   'app/src/testPlay/java/dev/example/PlayTest.kt', 'app/src/main/java/dev/example/Single.kt',
                   f'{PACKAGE_DIR}/SingleTest.kt', '']
        selected, log = touched_test_classes(touched, root)
        self.assertEqual(selected, ['dev.example.SingleTest', 'dev.example.FirstBehaviorTest',
                                    'dev.example.SecondBehaviorTest', 'dev.example.ZapstoreTest'])
        self.assertIn(f'skip {PACKAGE_DIR}/DeletedTest.kt: deleted', log)
        self.assertIn(f'skip {PACKAGE_DIR}/FakeClock.kt: no runnable @Test class', log)
        self.assertIn(f'run dev.example.SingleTest ({PACKAGE_DIR}/SingleTest.kt)', log)

    def test_main_prints_one_argument_per_line_and_logs_to_stderr(self):
        root = self.tree({f'{PACKAGE_DIR}/Behaviors.kt': MULTI, 'paths.txt': f'{PACKAGE_DIR}/Behaviors.kt\n'})
        out, err = io.StringIO(), io.StringIO()
        self.assertEqual(main([str(root / 'paths.txt')], root, out, err), 0)
        self.assertEqual(out.getvalue().splitlines(), ['--tests', 'dev.example.FirstBehaviorTest',
                                                       '--tests', 'dev.example.SecondBehaviorTest'])
        self.assertIn('touched unit tests: 2 class(es) selected', err.getvalue())
        out, err = io.StringIO(), io.StringIO()
        (root / 'paths.txt').write_text('README.md\n')
        self.assertEqual(main([str(root / 'paths.txt')], root, out, err), 0)
        self.assertEqual(out.getvalue(), '')
        self.assertEqual(main([], root, out, err), 2)

    def test_checked_in_multi_class_files_select_every_test_class(self):
        """Files whose name matches none of their classes still select their tests."""
        path = 'app/src/test/java/dev/ipf/whitenoise/android/diagnostics/PerformanceDiagnosticsTest.kt'
        selected, _ = touched_test_classes([path], ROOT)
        self.assertEqual(selected, ['dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnosticSchemaTest',
                                    'dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnosticBuildGateTest'])


if __name__ == '__main__':
    unittest.main()
