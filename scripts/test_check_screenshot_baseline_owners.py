"""Behavioral tests for the committed screenshot-golden owner registry."""

import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    'screenshot_baseline_owners', ROOT / 'scripts/check_screenshot_baseline_owners.py',
)
owners = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(owners)
CAPTURING_SCREENSHOT = '''
class ChatRowScreenshotTest {
    @Test
    fun light() = composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_row_light.png")
}
'''
MIXED_OWNER = '''
class HistoryBoundaryTest {
    @Test
    fun lightBoundary() = capture("light")

    @Test
    @Suppress("LongMethod") // Keep the comment between annotations.
    fun boundaryKeepsAccessibilityLabel() = assertTrue(true)

    private fun capture(name: String) = composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
}
'''
REGISTRY = '*ScreenshotTest\n*.HistoryBoundaryTest.lightBoundary\n'
# The registered capture plus a newly added one that no method filter names and no golden backs.
MIXED_OWNER_WITH_NEW_CAPTURE = MIXED_OWNER.replace(
    '    private fun capture',
    '    @Test\n    fun darkBoundary() = capture("dark")\n\n    private fun capture',
)
DIAGNOSTIC_CAPTURE = '''
class DiagnosticCaptureTest {
    @Test
    fun layoutProbe() = composeRule.onRoot().captureRoboImage("build/diagnostics/layout_probe.png")
}
'''


class ScreenshotOwnerFixture:
    """A throwaway repository holding unit-test sources, goldens and a registry."""

    def __init__(self, directory, registry=REGISTRY, sources=None, goldens=('chat_row_light.png', 'light.png')):
        """Write the given sources, PNG names and registry under the temporary root."""
        self.root = Path(directory)
        package = self.root / 'app/src/test/java/dev/example'
        package.mkdir(parents=True)
        for name, text in (sources or {
            'ChatRowScreenshotTest': CAPTURING_SCREENSHOT,
            'HistoryBoundaryTest': MIXED_OWNER,
        }).items():
            (package / f'{name}.kt').write_text(text)
        snapshots = self.root / owners.SNAPSHOTS
        snapshots.mkdir(parents=True)
        for golden in goldens:
            (snapshots / golden).parent.mkdir(parents=True, exist_ok=True)
            (snapshots / golden).write_bytes(b'png')
        (self.root / owners.REGISTRY).parent.mkdir(parents=True)
        (self.root / owners.REGISTRY).write_text(registry)

    def summary(self, *compared, kind='unchanged'):
        """Model Roborazzi's results-summary.json for goldens compared in this checkout."""
        snapshots = self.root / owners.SNAPSHOTS
        return {'results': [{'golden_file_path': str(snapshots / name), 'type': kind} for name in compared]}

    def run(self, *argv):
        """Run the CLI against this fixture and capture its status and output."""
        out, err = io.StringIO(), io.StringIO()
        status = owners.main(list(argv), root=self.root, out=out, err=err)
        return status, out.getvalue(), err.getvalue()


class ScreenshotBaselineOwnersTest(unittest.TestCase):
    """Committed goldens stay owned by the curated screenshot selection."""

    def fixture(self, **kwargs):
        """Create an isolated fixture repository that is removed after the test."""
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        return ScreenshotOwnerFixture(directory.name, **kwargs)

    def test_repository_registry_is_consistent(self):
        """The checked-in registry resolves against the real unit-test sources."""
        self.assertEqual(owners.static_problems(ROOT, (ROOT / owners.REGISTRY).read_text()), [])

    def test_complete_registry_passes(self):
        """A suffix owner plus a method-level owner covers both capturing classes."""
        status, out, err = self.fixture().run()
        self.assertEqual(status, 0, err)
        self.assertIn('every committed golden has a selected owner', out)

    def test_removed_owner_filter_fails(self):
        """Dropping a mixed-name owner leaves its capturing class unselected."""
        status, _, err = self.fixture(registry='*ScreenshotTest\n').run()
        self.assertEqual(status, 1)
        self.assertIn('HistoryBoundaryTest calls captureRoboImage but is not selected', err)

    def test_removed_suffix_filter_fails(self):
        """Dropping the *ScreenshotTest rule orphans every screenshot class."""
        status, _, err = self.fixture(registry='*.HistoryBoundaryTest.lightBoundary\n').run()
        self.assertEqual(status, 1)
        self.assertIn('ChatRowScreenshotTest calls captureRoboImage but is not selected', err)

    def test_stale_method_filter_fails(self):
        """A renamed or deleted golden-producing method cannot stay registered."""
        status, _, err = self.fixture(registry=REGISTRY + '*.HistoryBoundaryTest.darkBoundary\n').run()
        self.assertEqual(status, 1)
        self.assertIn('*.HistoryBoundaryTest.darkBoundary names no @Test method', err)

    def test_annotated_test_method_is_recognized(self):
        """Annotations and comments between @Test and fun still declare a test method."""
        registry = REGISTRY + '*.HistoryBoundaryTest.boundaryKeepsAccessibilityLabel\n'
        status, _, err = self.fixture(registry=registry).run()
        self.assertEqual(status, 0, err)

    def test_owner_without_captures_fails(self):
        """A registered class must actually capture a Roborazzi image."""
        sources = {'ChatRowScreenshotTest': CAPTURING_SCREENSHOT, 'PlainTest': 'class PlainTest { @Test fun a() {} }'}
        status, _, err = self.fixture(registry='*ScreenshotTest\n*.PlainTest\n', sources=sources).run()
        self.assertEqual(status, 1)
        self.assertIn('*.PlainTest names a class that captures no Roborazzi image', err)

    def test_missing_owner_class_fails(self):
        """A filter naming a deleted class is reported instead of selecting nothing."""
        status, _, err = self.fixture(registry=REGISTRY + '*.GoneTest\n').run()
        self.assertEqual(status, 1)
        self.assertIn('*.GoneTest must name exactly one unit-test class, found 0', err)

    def test_diagnostic_capture_may_stay_unselected(self):
        """A capture that owns no committed golden can be declared diagnostic-only."""
        status, _, err = self.fixture(registry='*ScreenshotTest\ndiagnostic: HistoryBoundaryTest\n').run()
        self.assertEqual(status, 0, err)

    def test_diagnostic_cannot_also_be_an_owner(self):
        """One class is either a golden owner or diagnostic-only, never both."""
        status, _, err = self.fixture(registry=REGISTRY + 'diagnostic: HistoryBoundaryTest\n').run()
        self.assertEqual(status, 1)
        self.assertIn('HistoryBoundaryTest is both a golden owner and diagnostic-only', err)

    def test_malformed_and_duplicate_filters_fail(self):
        """Only the three supported filter shapes are accepted, each at most once."""
        status, _, err = self.fixture(registry=REGISTRY + 'HistoryBoundaryTest\n*ScreenshotTest\n').run()
        self.assertEqual(status, 1)
        self.assertIn("unsupported filter 'HistoryBoundaryTest'", err)
        self.assertIn("duplicate filter '*ScreenshotTest'", err)

    def test_literal_golden_without_a_committed_png_fails(self):
        """A capture whose literal golden path has no PNG fails before any shard records it."""
        fixture = self.fixture(goldens=('light.png',))
        status, _, err = fixture.run()
        self.assertEqual(status, 1)
        self.assertIn('ChatRowScreenshotTest records chat_row_light.png, which has no committed PNG', err)

    def test_golden_path_derived_from_another_fails(self):
        """A path built from another golden is invisible to the literal check, so it must be written out."""
        derived = CAPTURING_SCREENSHOT.replace(
            '    @Test\n    fun light()',
            '    @Test\n    fun filtered() =\n'
            '        composeRule.onRoot().captureRoboImage(path.replace(".png", "_filtered.png"))\n'
            '\n    @Test\n    fun light()',
        )
        fixture = self.fixture(sources={'ChatRowScreenshotTest': derived, 'HistoryBoundaryTest': MIXED_OWNER})
        status, _, err = fixture.run()
        self.assertEqual(status, 1)
        self.assertIn('ChatRowScreenshotTest derives a golden path from another', err)

    def test_helper_templates_resolve_only_unconditional_literal_calls(self):
        """A conditional capture or a helper with a computed argument is left to the verification run."""
        conditional = MIXED_OWNER_WITH_NEW_CAPTURE.replace(
            '= composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")',
            '{\n        if (name != "dark") composeRule.onRoot()'
            '.captureRoboImage("src/test/snapshots/$name.png")\n    }',
        )
        taken = MIXED_OWNER_WITH_NEW_CAPTURE.replace(
            '"src/test/snapshots/$name.png")', '"src/test/snapshots/${name}.png".takeUnless { name == "dark" })',
        )
        computed = MIXED_OWNER_WITH_NEW_CAPTURE.replace('capture("dark")', 'capture(variant.name)')
        for source in (conditional, taken, computed):
            with self.subTest(source=source):
                sources = {'ChatRowScreenshotTest': CAPTURING_SCREENSHOT, 'HistoryBoundaryTest': source}
                status, _, err = self.fixture(sources=sources).run()
                self.assertEqual(status, 0, err)

    def test_gradle_arguments_preserve_registry_order(self):
        """The CI step receives one --tests pair per registered owner."""
        status, out, err = self.fixture().run('--gradle-test-args')
        self.assertEqual(status, 0, err)
        self.assertEqual(
            out.splitlines(),
            ['--tests', '*ScreenshotTest', '--tests', '*.HistoryBoundaryTest.lightBoundary'],
        )

    def test_touched_mixed_class_runs_whole_beside_the_registry_run(self):
        """A capture added beside a registered one gets its own whole-class run."""
        sources = {'ChatRowScreenshotTest': CAPTURING_SCREENSHOT, 'HistoryBoundaryTest': MIXED_OWNER_WITH_NEW_CAPTURE}
        fixture = self.fixture(sources=sources)
        # The static check resolves capture("dark") through the helper's template and names the missing golden.
        status, _, err = fixture.run()
        self.assertEqual(status, 1)
        self.assertIn('HistoryBoundaryTest records dark.png, which has no committed PNG', err)
        # The comparison check accepts the uncovered capture: no summary compared it and no golden backs it.
        results = fixture.root / 'summary.json'
        results.write_text(json.dumps(fixture.summary('chat_row_light.png', 'light.png')))
        self.assertEqual(fixture.run('--results', str(results))[0], 0)
        touched = fixture.root / 'touched.txt'
        touched.write_text('app/src/test/java/dev/example/HistoryBoundaryTest.kt\n')
        status, out, err = fixture.run('--touched-class-args', str(touched))
        self.assertEqual(status, 0, err)
        self.assertEqual(out.splitlines(), ['--tests', '*.HistoryBoundaryTest'])
        # The registry run, whose summary is the coverage evidence, keeps its method filters.
        self.assertEqual(
            fixture.run('--gradle-test-args')[1].splitlines(),
            ['--tests', '*ScreenshotTest', '--tests', '*.HistoryBoundaryTest.lightBoundary'],
        )

    def test_touched_class_run_skips_classes_without_method_filters(self):
        """Other source sets, whole-class owners and diagnostic classes add no run; test fixtures do."""
        registry = (REGISTRY + '*.HistoryBoundaryTest.boundaryKeepsAccessibilityLabel\n'
                    '*.WholeBoundaryTest\n*.WholeBoundaryTest.lightBoundary\ndiagnostic: DiagnosticCaptureTest\n')
        sources = {'ChatRowScreenshotTest': CAPTURING_SCREENSHOT, 'HistoryBoundaryTest': MIXED_OWNER,
                   'WholeBoundaryTest': MIXED_OWNER.replace('HistoryBoundaryTest', 'WholeBoundaryTest'),
                   'DiagnosticCaptureTest': DIAGNOSTIC_CAPTURE}
        self.assertEqual(self.fixture(registry=registry, sources=sources).run()[0], 0)
        touched = [
            'app/src/main/java/dev/example/HistoryBoundaryTest.kt',
            'app/src/androidTest/java/dev/example/HistoryBoundaryTest.kt',
            'app/src/test/java/dev/example/ChatRowScreenshotTest.kt',
            'app/src/test/java/dev/example/WholeBoundaryTest.kt',
            'app/src/test/java/dev/example/DiagnosticCaptureTest.kt',
        ]
        self.assertEqual(owners.touched_class_args(registry, touched), [])
        self.assertEqual(
            owners.touched_class_args(registry, ['app/src/testFixtures/java/dev/example/HistoryBoundaryTest.kt']),
            ['--tests', '*.HistoryBoundaryTest'],
        )

    def test_touched_class_run_prints_nothing_when_no_class_qualifies(self):
        """An empty result prints no line, so the workflow skips the extra run."""
        fixture = self.fixture()
        touched = fixture.root / 'touched.txt'
        touched.write_text('README.md\n')
        self.assertEqual(fixture.run('--touched-class-args', str(touched)), (0, '', ''))
        status, _, err = self.fixture(registry='*ScreenshotTest\nbad filter\n').run('--touched-class-args', str(touched))
        self.assertEqual(status, 1)
        self.assertIn('unsupported filter', err)

    def test_gradle_arguments_refuse_an_empty_registry(self):
        """An empty selection must never fall back to running the whole unit suite."""
        status, out, err = self.fixture(registry='# nothing\n').run('--gradle-test-args')
        self.assertEqual(status, 1)
        self.assertEqual(out, '')
        self.assertIn('registry selects no owners', err)

    def test_results_covering_every_golden_pass(self):
        """A verification run that compared every committed PNG passes."""
        fixture = self.fixture()
        results = fixture.root / 'summary.json'
        results.write_text(json.dumps(fixture.summary('chat_row_light.png', 'light.png')))
        status, _, err = fixture.run('--results', str(results))
        self.assertEqual(status, 0, err)

    def test_uncompared_golden_fails_by_name(self):
        """A committed PNG that no selected test compared is named in the failure."""
        fixture = self.fixture()
        results = fixture.root / 'summary.json'
        results.write_text(json.dumps(fixture.summary('chat_row_light.png')))
        status, _, err = fixture.run('--results', str(results))
        self.assertEqual(status, 1)
        self.assertIn('light.png was not compared', err)

    def test_uncompared_nested_golden_fails_when_flat_goldens_are_covered(self):
        """A golden in a subdirectory is matched by its relative path, never by its file name."""
        fixture = self.fixture(goldens=('chat_row_light.png', 'light.png', 'composer/light.png'))
        results = fixture.root / 'summary.json'
        results.write_text(json.dumps(fixture.summary('chat_row_light.png', 'light.png')))
        status, _, err = fixture.run('--results', str(results))
        self.assertEqual(status, 1)
        self.assertIn('composer/light.png was not compared', err)
        self.assertNotIn('owner: light.png was not compared', err)
        results.write_text(json.dumps(fixture.summary('chat_row_light.png', 'light.png', 'composer/light.png')))
        status, _, err = fixture.run('--results', str(results))
        self.assertEqual(status, 0, err)

    def test_recorded_or_foreign_results_do_not_count_as_comparisons(self):
        """Fresh recordings and images outside the golden directory prove nothing."""
        fixture = self.fixture()
        summary = fixture.summary('chat_row_light.png')
        summary['results'] += fixture.summary('light.png', kind='recorded')['results']
        summary['results'].append({'golden_file_path': str(fixture.root / 'build/light.png'), 'type': 'unchanged'})
        results = fixture.root / 'summary.json'
        results.write_text(json.dumps(summary))
        status, _, err = fixture.run('--results', str(results))
        self.assertEqual(status, 1)
        self.assertIn('light.png was not compared', err)

    def test_shard_summaries_cover_goldens_together(self):
        """Sharded runs pass when each golden was compared by some shard."""
        fixture = self.fixture()
        first, second = fixture.root / 'shard-0.json', fixture.root / 'shard-1.json'
        first.write_text(json.dumps(fixture.summary('chat_row_light.png')))
        second.write_text(json.dumps(fixture.summary('light.png')))
        status, _, err = fixture.run('--results', str(first), str(second))
        self.assertEqual(status, 0, err)

    def test_one_missing_shard_summary_fails(self):
        """A shard that wrote no summary fails even when the others cover every golden."""
        fixture = self.fixture()
        results = fixture.root / 'shard-0.json'
        results.write_text(json.dumps(fixture.summary('chat_row_light.png', 'light.png')))
        status, _, err = fixture.run('--results', str(results), str(fixture.root / 'shard-1.json'))
        self.assertEqual(status, 1)
        self.assertIn('missing results summary', err)

    def test_missing_results_summary_fails(self):
        """A verification step that produced no summary cannot pass the coverage check."""
        fixture = self.fixture()
        status, _, err = fixture.run('--results', str(fixture.root / 'absent.json'))
        self.assertEqual(status, 1)
        self.assertIn('missing results summary', err)


if __name__ == '__main__':
    unittest.main()
