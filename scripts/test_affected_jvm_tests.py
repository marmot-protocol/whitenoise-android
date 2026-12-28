"""Check which unchanged JVM test classes a production change selects."""

from pathlib import Path
import subprocess
import tempfile
import unittest

from scripts.affected_jvm_tests import rank_tests, touched_lines, touched_names
from scripts.run_changed_jvm_tests import AFFECTED_CLASS_LIMIT, affected_classes


SOURCE = 'app/src/main/java/example/RelayQueue.kt'
TESTS = Path('app/src/test/java/example')
QUEUE = '''package example

class RelayQueue {
    fun publishNext() = drainOnce()

    private fun drainOnce() = 1

    fun unrelatedMember() = 2
}

internal fun relayQueueLabel() = "queue"
'''


class TouchedNamesTest(unittest.TestCase):
    """Follow a changed line to the names that a test can use."""

    def test_a_changed_private_function_reaches_its_callers(self):
        """A test cannot name a private function, so its callers stand in for it."""
        names = touched_names(QUEUE, {5})
        self.assertEqual({'publishNext', 'RelayQueue'}, names.keys())
        self.assertGreater(names['publishNext'], names['RelayQueue'])

    def test_a_changed_top_level_function_names_only_itself(self):
        """Siblings in the file are not affected."""
        self.assertEqual({'relayQueueLabel'}, touched_names(QUEUE, {10}).keys())

    def test_a_local_does_not_hide_the_function_around_it(self):
        """A change below a local still reaches the callers of the private function that holds it."""
        text = ('fun openChat() = submitThing()\n\nprivate fun submitThing() {\n'
                '    val command = 1\n    send(command)\n}\n')
        self.assertEqual({'openChat'}, touched_names(text, {4}).keys())

    def test_a_companion_constant_reaches_its_users(self):
        """Members of a companion are its own, not part of the function above it."""
        for modifier in ('', 'private '):
            text = ('class Relay {\n    fun above() = 1\n\n    fun limited() = LIMIT\n\n    fun between() = 2\n\n'
                    f'    {modifier}companion object {{\n        const val OTHER = 1\n'
                    f'        {"" if modifier else "private "}const val LIMIT = 3\n    }}\n}}\n')
            self.assertEqual({'limited', 'Relay'}, touched_names(text, {9}).keys())

    def test_a_local_after_a_companion_is_no_companion_member(self):
        """A companion ends at its closing brace, also when no declaration follows it."""
        text = 'class Relay {\n    companion object {\n    }\n\n    init {\n        val local = 1\n    }\n}\n'
        self.assertEqual({'Relay'}, touched_names(text, {5}).keys())

    def test_an_annotation_on_the_same_line_keeps_the_declaration(self):
        """The changed function is named, not the one above it."""
        for annotation in ('@Composable', '@Suppress("A", "B") @Composable', '@androidx.annotation.VisibleForTesting'):
            text = f'fun rowAbove() = 1\n\n{annotation} internal fun RowBody() {{\n    draw()\n}}\n'
            self.assertEqual({'RowBody'}, touched_names(text, {3}).keys())


class RankTestsTest(unittest.TestCase):
    """Order tests by the strength of their link to the change."""

    def test_a_source_reading_test_ranks_before_a_caller_and_unrelated_tests_are_left_out(self):
        """Tests that read a source file as text break without calling anything in it."""
        tests = {
            'ReadsSourceTest.kt': 'val source = File("RelayQueue.kt").readText()',
            'CallsTest.kt': 'RelayQueue().publishNext()',
            'UnrelatedTest.kt': 'RelayList().size',
        }
        self.assertEqual(['ReadsSourceTest.kt', 'CallsTest.kt'], rank_tests({SOURCE: (QUEUE, {5})}, tests))

    def test_a_file_name_inside_a_longer_one_is_no_link(self):
        """A test that reads another file must not take a place because the names end alike."""
        self.assertEqual([], rank_tests({SOURCE: (QUEUE, {5})}, {'T.kt': 'File("StrictRelayQueue.kt").readText()'}))

    def test_a_rare_name_outweighs_a_common_one(self):
        """A name that many tests use says little about any one of them."""
        text = 'fun commonName() = 1\nfun rareName() = 2\n'
        tests = {f'Common{index}Test.kt': 'commonName()' for index in range(5)} | {'RareTest.kt': 'rareName()'}
        self.assertEqual('RareTest.kt', rank_tests({SOURCE: (text, {0, 1})}, tests)[0])


class AffectedClassesTest(unittest.TestCase):
    """Select classes from a real checkout and diff."""

    def commit(self, root):
        """Record the current tree and return its commit."""
        subprocess.run(['git', 'add', '.'], cwd=root, check=True)
        subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'commit.gpgsign=false',
                        'commit', '-qm', 'x'], cwd=root, check=True)
        return subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()

    def select(self, before, after, tests, edited=(), source_path=SOURCE):
        """Commit a source change beside unchanged tests and return the selection."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            source = root / source_path
            source.parent.mkdir(parents=True)
            (root / TESTS).mkdir(parents=True)
            source.write_text(before)
            for name, body in tests.items():
                (root / TESTS / f'{name}.kt').write_text(f'package example\n\n{body}\n')
            base = self.commit(root)
            source.write_text(after) if after else source.unlink()
            head = self.commit(root)
            if after:
                self.assertEqual({5}, touched_lines(base, head, source_path, root))
            raw = subprocess.check_output(['git', 'diff', '--raw', '--no-abbrev', '--no-renames', '-z', base, head],
                                          cwd=root)
            return affected_classes(raw, base, head, edited, root)

    def test_an_unchanged_test_of_a_changed_function_is_selected(self):
        """The regression that reaches develop is in a test that the pull request does not touch."""
        selected = self.select(QUEUE, QUEUE.replace('drainOnce() = 1', 'drainOnce() = 3'), {
            'PublishTest': 'class PublishTest {\n    @Test fun case() { queue.publishNext() }\n}',
            'OtherTest': 'class OtherTest {\n    @Test fun case() { other() }\n}',
        })
        self.assertEqual(['example.PublishTest'], selected)

    def test_a_deleted_source_selects_nothing(self):
        """Compilation already reports a test that uses a deleted declaration."""
        self.assertEqual([], self.select(QUEUE, '', {'PublishTest': 'class PublishTest { publishNext() }'}))

    def test_the_selection_is_bounded(self):
        """A widely used name cannot turn the quick check into the full suite."""
        tests = {f'Caller{index}Test': f'class Caller{index}Test {{ fun a() = publishNext() }}'
                 for index in range(AFFECTED_CLASS_LIMIT + 5)}
        selected = self.select(QUEUE, QUEUE.replace('drainOnce() = 1', 'drainOnce() = 3'), tests)
        self.assertEqual(AFFECTED_CLASS_LIMIT, len(selected))

    def test_edited_tests_do_not_use_up_the_selection(self):
        """Edited classes run anyway, so the bound applies to the others."""
        tests = {f'Caller{index:02}Test': f'class Caller{index:02}Test {{ fun a() = publishNext() }}'
                 for index in range(AFFECTED_CLASS_LIMIT + 5)}
        edited = [f'example.Caller{index:02}Test' for index in range(5)]
        selected = self.select(QUEUE, QUEUE.replace('drainOnce() = 1', 'drainOnce() = 3'), tests, edited)
        self.assertEqual([f'example.{name}' for name in list(tests)[5:]], selected)

    def test_screenshot_tests_are_left_to_their_own_check(self):
        """Visual changes run them in the screenshot precheck."""
        self.assertEqual([], self.select(QUEUE, QUEUE.replace('drainOnce() = 1', 'drainOnce() = 3'), {
            'QueueScreenshotTest': 'class QueueScreenshotTest { fun a() = publishNext() }'}))

    def test_distribution_sources_select_tests_too(self):
        """Code that only the Zapstore build contains has unit tests as well."""
        selected = self.select(QUEUE, QUEUE.replace('drainOnce() = 1', 'drainOnce() = 3'),
                               {'PublishTest': 'class PublishTest { fun a() = publishNext() }'},
                               source_path='app/src/zapstore/java/example/RelayQueue.kt')
        self.assertEqual(['example.PublishTest'], selected)


if __name__ == '__main__':
    unittest.main()
