"""Exercise the suite and failed-test names the connected job prints, and their workflow steps."""

import importlib.util
import io
import json
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    'report_instrumented_failures', ROOT / 'scripts/report_instrumented_failures.py')
reporter = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(reporter)
APP = 'app/build/outputs/androidTest-results'
CRYPTO = 'cryptoBenchmark/build/outputs/androidTest-results'
FAILED = '<failure>java.lang.AssertionError: expected 1 but was 2\n\tat Foo.kt:3</failure>'


def write_report(directory, *cases, name='TEST-emulator.xml'):
    """Write one connected report whose cases are (class, method, inner XML)."""
    directory.mkdir(parents=True, exist_ok=True)
    body = ''.join(f'<testcase classname="{owner}" name="{method}">{inner}</testcase>'
                   for owner, method, inner in cases)
    (directory / name).write_text(f'<testsuites><testsuite>{body}</testsuite></testsuites>')


def report(*directories):
    """Run the reporter over directories and return its exit status and output."""
    out = io.StringIO()
    return reporter.main([str(directory) for directory in directories], out), out.getvalue()


def connected_job():
    """Return the parsed connected job and the whole workflow."""
    workflow = yaml.safe_load((ROOT / '.github/workflows/android-instrumented.yml').read_text())
    return workflow['jobs']['instrumented'], workflow


def run_step(command, root, **environment):
    """Run a step's real shell command in root and return its result and step summary."""
    summary = root / 'summary.md'
    result = subprocess.run(['bash', '-e', '-o', 'pipefail', '-c', command], cwd=root, capture_output=True, text=True,
                            timeout=30, env={**os.environ, 'GITHUB_STEP_SUMMARY': str(summary), **environment})
    return result, summary.read_text() if summary.exists() else ''


class ReportInstrumentedFailuresTest(unittest.TestCase):
    def setUp(self):
        """Give each test its own results directory."""
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)

    def test_names_only_failed_cases_with_their_first_failure_line(self):
        """Passed and skipped cases stay out of the list; failures and errors carry one line each."""
        write_report(self.root / 'connected', ('a.PassTest', 'passes', ''), ('a.SkipTest', 'skips', '<skipped/>'),
                     ('a.FailTest', 'fails', FAILED), ('a.ErrorTest', 'errors', '<error message="boom&#10;more"/>'))
        status, output = report(self.root)
        self.assertEqual(0, status)
        self.assertEqual(
            ['FAILED a.FailTest#fails: java.lang.AssertionError: expected 1 but was 2',
             'FAILED a.ErrorTest#errors: boom'],
            [line for line in output.splitlines() if line.startswith('FAILED')])
        self.assertIn('2 failed of 4 reported test cases', output)
        self.assertNotIn('No report names a failed test', output)

    def test_missing_report_is_stated_beside_failures_from_another_suite(self):
        """A suite without a report is stated and does not hide the other suite."""
        write_report(self.root / 'app', ('a.FailTest', 'fails', FAILED))
        status, output = report(self.root / 'app', self.root / 'crypto')
        self.assertEqual(0, status)
        self.assertIn('FAILED a.FailTest#fails', output)
        self.assertIn(f"{self.root / 'crypto'}: no JUnit report found", output)

    def test_broken_report_is_stated_and_does_not_hide_a_readable_one(self):
        """Empty, truncated and undecodable reports are stated while readable ones still count."""
        write_report(self.root, ('a.FailTest', 'fails', FAILED), name='TEST-b.xml')
        for broken in (b'', b'<testsuites><testsuite>', b'\xff\xfe\x00', b'<?xml version="1.0" encoding="nope"?><a/>'):
            with self.subTest(broken=broken):
                (self.root / 'TEST-a.xml').write_bytes(broken)
                status, output = report(self.root)
                self.assertEqual(0, status)
                self.assertRegex(output, r'TEST-a\.xml: unreadable JUnit report, failures may be missing here')
                self.assertIn('FAILED a.FailTest#fails', output)

    def test_failure_outside_a_test_case_points_to_the_failed_step(self):
        """A failed step with only passing cases never reads as a pass."""
        write_report(self.root, ('a.PassTest', 'passes', ''))
        status, output = report(self.root)
        self.assertEqual(0, status)
        self.assertIn('0 failed of 1 reported test cases', output)
        self.assertIn('No report names a failed test. See the log of the failed test step', output)

    def test_failure_text_stays_on_one_bounded_line(self):
        """Long, blank-led and empty failure text each give one bounded line."""
        write_report(self.root, ('a.LongTest', 'fails', f'<failure>\n\n  x\t{"y" * 1000}</failure>'),
                     ('a.EmptyTest', 'fails', '<failure/>'))
        lines = [line for line in report(self.root)[1].splitlines() if line.startswith('FAILED')]
        prefix = 'FAILED a.LongTest#fails: '
        self.assertTrue(lines[0].startswith(prefix + 'x y') and lines[0].endswith('...'))
        self.assertEqual(reporter.MAX_LINE, len(lines[0]) - len(prefix))
        self.assertEqual('FAILED a.EmptyTest#fails: no failure text in the report', lines[1])


class ConnectedFailureStepTest(unittest.TestCase):
    def setUp(self):
        """Find the reporting step in the parsed workflow."""
        self.steps = connected_job()[0]['steps']
        self.index = next(i for i, step in enumerate(self.steps) if step.get('name') == 'Name failed connected tests')

    def test_step_runs_only_after_the_connected_tests_failed(self):
        """The step follows the test step and cannot run on a passing job."""
        tests = self.steps[self.index - 1]
        self.assertEqual(('Run connected Android tests', 'connected_tests'), (tests['name'], tests['id']))
        self.assertNotIn('continue-on-error', tests)
        self.assertEqual("failure() && steps.connected_tests.outcome == 'failure'", self.steps[self.index]['if'])

    def test_step_command_reads_both_connected_suites_and_exits_zero(self):
        """The real command names a failure, repeats it in the summary and exits 0."""
        command = self.steps[self.index]['run']
        self.assertEqual([APP, CRYPTO], re.findall(r'\S+/androidTest-results', command))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'scripts').symlink_to(ROOT / 'scripts')
            write_report(root / APP / 'connected/debug', ('a.FailTest', 'fails', FAILED))
            result, summary = run_step(command, root)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('FAILED a.FailTest#fails: java.lang.AssertionError', result.stdout)
        self.assertIn(f'{CRYPTO}: no JUnit report found', result.stdout)
        self.assertEqual(result.stdout, summary)


class ConnectedSuiteStepTest(unittest.TestCase):
    NOT_FOCUSED = {'connected_shards', 'maestro_negative_control'}

    def setUp(self):
        """Read the boolean dispatch inputs from the parsed workflow."""
        self.job, self.workflow = connected_job()
        # YAML 1.1 reads the workflow's bare "on" key as True.
        inputs = self.workflow[True]['workflow_dispatch']['inputs']
        self.booleans = {name for name, value in inputs.items() if value['type'] == 'boolean'}

    def suite(self, event, shards=1, shard=0, **selected):
        """Return the line the first step prints, after checking that the summary repeats it."""
        inputs = {**dict.fromkeys(self.booleans, False), 'media_sandbox_api': '30', **selected}
        with tempfile.TemporaryDirectory() as temporary:
            result, summary = run_step(
                self.job['steps'][0]['run'], Path(temporary), CI_EVENT=event,
                DISPATCH_INPUTS=json.dumps(inputs if event == 'workflow_dispatch' else {}),
                INSTRUMENTED_SHARD_COUNT=str(shards), INSTRUMENTED_SHARD_INDEX=str(shard))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(result.stdout, summary)
        return result.stdout

    def test_first_step_states_the_suite_from_the_real_event_and_inputs(self):
        """The suite is stated first, always, and from the event and inputs of the run."""
        step = self.job['steps'][0]
        self.assertEqual('State the selected connected suite', step['name'])
        self.assertNotIn('if', step)
        self.assertEqual({'CI_EVENT': '${{ github.event_name }}', 'DISPATCH_INPUTS': '${{ toJSON(inputs) }}'},
                         step['env'])

    def test_every_focused_input_is_named_and_never_reads_as_the_full_suite(self):
        """A new focused input must also join the selection that refuses to shard it."""
        focused = self.booleans - self.NOT_FOCUSED
        selection = next(step for step in self.workflow['jobs']['changes']['steps'] if step.get('id') == 'shards')
        self.assertEqual(focused, set(re.findall(r'inputs\.(\w+)', selection['env']['FOCUSED_SUITE'])))
        for name in sorted(focused):
            with self.subTest(name=name):
                self.assertEqual(f'Selected connected suite: {name} only. This is NOT the full suite.\n',
                                 self.suite('workflow_dispatch', **{name: True}))

    def test_pull_request_smoke_is_not_the_full_suite(self):
        """A pull request run states that it covers smoke classes only."""
        self.assertIn('smoke classes only. This is NOT the full suite.', self.suite('pull_request'))

    def test_full_suite_names_its_shard(self):
        """A full run says so, and a sharded one says which part it covers."""
        for event in ('push', 'workflow_dispatch'):
            self.assertEqual('Selected connected suite: full suite.\n', self.suite(event))
            self.assertIn('full suite, shard 1 only (2 shards', self.suite(event, shards=2, shard=1))
        self.assertIn('full suite, shard 0 only', self.suite('workflow_dispatch', shards=2, connected_shards=True))


if __name__ == '__main__':
    unittest.main()
