"""Execute the workflow's aggregate gate against GitHub dependency outcomes."""

import io
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest

from scripts.check_fuzz_pr_triggers import pr_paths
from scripts.check_screenshot_baseline_owners import gradle_test_args, touched_class_args
from scripts.check_runtime_listener_coverage import OWNER, check_coverage
from scripts.prepare_media_decoder import ABIS, cache_key as media_decoder_cache_key
from scripts.report_android_ci_stability import FULL_TEST_JOBS
from scripts.require_green_android_ci import (
    AGGREGATE_DEPENDENCIES,
    AGGREGATE_MATRIX_PREFIXES,
    FULL_UNIT_SHARDS,
    UNIT_SHARD_COUNT,
)
from scripts.run_changed_jvm_tests import effective_deadline, prefetch_budgets
from scripts.select_instrumented_lanes import matches


ROOT = Path(__file__).resolve().parents[1]
WORKFLOW = ROOT / '.github/workflows/android-ci.yml'
PR_PRIMARY_MATRIX = (
    "        flavor: ${{ fromJSON(github.event_name == 'pull_request' && needs.changes.outputs.full_matrix != 'true' && '[\"Zapstore\"]' "
    "|| '[\"Zapstore\", \"Play\"]') }}\n"
)
APP_BUILD = Path(__file__).resolve().parents[1] / 'app/build.gradle.kts'


class AndroidCiGateTest(unittest.TestCase):
    """Keep failures from becoming successful skipped aggregate checks."""

    @classmethod
    def setUpClass(cls):
        """Read the actual inline shell gate, avoiding a separate test-only copy."""
        cls.workflow = WORKFLOW.read_text()
        cls.changes = cls.job_block(cls.workflow, 'changes')
        cls.tooling_contracts = cls.job_block(cls.workflow, 'tooling-contracts')
        cls.build_contracts = cls.job_block(cls.workflow, 'build-contracts')
        cls.compose_compiler = cls.job_block(cls.workflow, 'compose-compiler')
        cls.static_analysis = cls.job_block(cls.workflow, 'static-analysis')
        cls.compile_tests = cls.job_block(cls.workflow, 'compile-tests')
        cls.tests_job = cls.job_block(cls.workflow, 'tests')
        cls.coverage = cls.job_block(cls.workflow, 'coverage')
        cls.secondary = cls.job_block(cls.workflow, 'secondary-variant')
        cls.gate = cls.job_block(cls.workflow, 'validate')
        cls.app_build = APP_BUILD.read_text()
        cls.script = cls.run_block(cls.gate)
        match = re.search(r'^    needs: \[([^\]]+)\]$', cls.gate, re.MULTILINE)
        cls.dependencies = [job.strip() for job in match.group(1).split(',')]

    def test_only_isolated_host_regressions_can_be_deferred(self):
        conditional = ('Test attachment fixture HTTP ledger and cancellation contracts',
                       'Test Maestro artifact and manual-only execution contracts')
        for name in conditional:
            step = self.named_step(self.tooling_contracts, name)
            self.assertIn("if: needs.changes.outputs.tooling_regressions != 'false'", step)
        source = self.named_step(self.tooling_contracts, 'Test Maestro production-source and screen contracts')
        self.assertNotIn('        if:', source)
        for suite in ('test_maestro_runtime.py', 'test_maestro_screen_coverage.py',
                      'test_maestro_modal_discovery.py'):
            self.assertIn(suite, source)
        for name in ('Validate committed dependency locks and supplier evidence',
                     'Validate fuzz PR production triggers',
                     'Validate Actions merge authorization boundary',
                     'Validate manual release guide',
                     'Test preview security and update contracts',
                     'Check committed screenshot golden owners'):
            self.assertNotIn('        if:', self.named_step(self.tooling_contracts, name))
        self.assertIn('    needs: changes', self.tooling_contracts)
        self.assertIn('tooling_regressions: ${{ steps.classify.outputs.tooling_regressions }}', self.changes)

    def test_kdoc_and_sentence_case_run_first_and_still_fail_the_job(self):
        """The fast process checks report right after checkout, hide no later step, and fail the job."""
        names = re.findall(r'^      - name: (.+)$', self.tooling_contracts, re.MULTILINE)
        check_name = 'Check touched-function KDoc and English sentence case'
        enforce_name = 'Fail on touched-function KDoc or English sentence case'
        self.assertEqual(
            names[:4],
            ['Checkout', 'Clean workspace before checkout retry', 'Checkout (retry)', check_name],
        )
        self.assertEqual(names[-1], enforce_name)
        check = self.named_step(self.tooling_contracts, check_name)
        self.assertIn('        id: process_checks\n', check)
        self.assertIn('        continue-on-error: true\n', check)
        enforce = self.named_step(self.tooling_contracts, enforce_name)
        self.assertIn("if: ${{ !cancelled() && steps.process_checks.outcome == 'failure' }}", enforce)
        self.assertIn('exit 1', enforce)

    @staticmethod
    def job_block(workflow, name):
        """Return one top-level job without depending on workflow job order."""
        marker = f'\n  {name}:\n'
        if workflow.count(marker) != 1:
            raise AssertionError(f'expected one {name!r} job, found {workflow.count(marker)}')
        remainder = workflow.split(marker, 1)[1]
        next_job = re.search(r'^  [a-z][a-z-]*:\n', remainder, re.MULTILINE)
        body = remainder[:next_job.start()] if next_job else remainder
        if '    runs-on:' not in body or '    steps:\n' not in body:
            raise AssertionError(f'job {name!r} is incomplete')
        return marker + body

    @staticmethod
    def run_block(job):
        """Read one inline shell block, stopping at the next YAML-level field."""
        marker = '        run: |\n'
        if marker not in job:
            raise AssertionError('expected an inline aggregate run block')
        body = []
        for line in job.split(marker, 1)[1].splitlines(keepends=True):
            if line.strip() and not line.startswith('          '):
                break
            body.append(line)
        if not any(line.strip() for line in body):
            raise AssertionError('aggregate run block is empty')
        return textwrap.dedent(''.join(body))

    @staticmethod
    def named_step(job, name):
        """Return one step block, anchored by its stable display name."""
        marker = f'      - name: {name}\n'
        if job.count(marker) != 1:
            raise AssertionError(f'expected one {name!r} step, found {job.count(marker)}')
        remainder = job.split(marker, 1)[1]
        return marker + remainder.split('\n      - ', 1)[0]

    @staticmethod
    def gradle_steps(job):
        """Return every named step block that invokes the Gradle wrapper."""
        blocks = re.split(r'(?=^      - name: )', job, flags=re.MULTILINE)
        return [block for block in blocks if './gradlew' in block]

    def run_gate(self, outcomes, event='pull_request', draft='false', mode='', base='master', develop_mode=''):
        """Run the production shell with synthetic, untrusted JSON input."""
        return subprocess.run(
            ['bash', '-c', self.script],
            env={**os.environ, 'JOB_RESULTS': json.dumps(outcomes), 'CI_EVENT': event,
                 'PR_DRAFT': draft, 'ANDROID_CI_MODE': mode, 'CI_BASE_REF': base,
                 'ANDROID_DEVELOP_CI_MODE': develop_mode},
            capture_output=True, text=True, check=False,
        )

    def successful_outcomes(self, event='pull_request', draft='false'):
        """Model GitHub's needs object, including empty per-job outputs.

        Ready PRs add the Play compile lane; every other event runs the full
        Play matrix instead, and drafts also defer Compose reports.
        """
        outcomes = {job: {'result': 'success', 'outputs': {}} for job in self.dependencies}
        outcomes['changes']['outputs'] = {'docs_only': 'false', 'supplemental_campaigns': 'true', 'precheck': 'false', 'ci_mode': 'legacy-pr' if event == 'pull_request' else 'full',
                                         'full_matrix': 'false' if event == 'pull_request' else 'true',
                                         'reuse': 'none', 'reuse_run': '', 'tree': '', 'lint_writer': 'false'}
        if event != 'pull_request' or draft == 'true':
            outcomes['secondary-variant']['result'] = 'skipped'
        # Compose compiler reports run on master, nightly and dispatch only.
        if event in {'pull_request', 'merge_group'}:
            outcomes['compose-compiler']['result'] = 'skipped'
        return outcomes

    def test_aggregate_script_excludes_following_conditional_step(self):
        """A later workflow-only step must never execute as aggregate shell."""
        job = (
            '    steps:\n'
            '      - name: Aggregate\n'
            '        run: |\n'
            "          printf '%s\\n' aggregate-only\n"
            '      # A conditional integration failure stays outside the gate.\n'
            '      - name: Integration failure\n'
            "        if: ${{ github.event_name == 'merge_group' }}\n"
            '        shell: bash\n'
            '        run: |\n'
            '          exit 91\n'
        )
        script = self.run_block(job)
        result = subprocess.run(['bash', '-c', script], capture_output=True, text=True, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'aggregate-only\n')
        self.assertNotIn('Integration failure', script)
        self.assertNotIn('exit 91', script)

    def test_aggregate_covers_every_job_and_runs_after_failures(self):
        """Every producer must reach the aggregate even after a dependency fails."""
        jobs = set(re.findall(r'^  ([a-z][a-z-]+):$', self.workflow.split('\njobs:\n', 1)[1], re.MULTILINE))
        # The merge-group watcher cancels the run but must never be one of the aggregate's needs.
        self.assertEqual(set(self.dependencies), jobs - {'validate', 'merge-group-fail-fast'})
        self.assertNotIn('merge-group-fail-fast', self.dependencies)
        self.assertIn('    if: always()\n', self.gate)
        self.assertIn("    name: Compile, test, ktlint, detekt, Android lint${{ github.event.pull_request.draft "
                      "&& ' (draft fast lane)' || '' }}\n", self.gate)
        self.assertIn('JOB_RESULTS: ${{ toJSON(needs) }}', self.gate)
        # Only the two proof steps, which merely save time later, may fail without failing the check.
        proof_steps = ('Write the validated tree proof', 'Retain the validated tree proof')
        for chunk in self.gate.split('\n      - name: ')[1:]:
            name = chunk.split('\n', 1)[0]
            self.assertEqual('continue-on-error: true' in chunk, name in proof_steps, name)

    def test_release_qualification_uses_only_aggregate_dependencies_for_cancellation(self):
        """Keep the cancelled-job allowance aligned with the real aggregate's needs."""
        names, matrix_prefixes = set(), set()
        for job in self.dependencies:
            header = self.job_block(self.workflow, job).split('    steps:', 1)[0]
            name = re.search(r'^    name: (.+)$', header, re.MULTILINE)[1]
            if '${{' in name:
                matrix_prefixes.add(name.partition('${{')[0])
            else:
                names.add(name)
        self.assertEqual(names, AGGREGATE_DEPENDENCIES)
        self.assertEqual(matrix_prefixes, set(AGGREGATE_MATRIX_PREFIXES))

    def test_inventory_reporting_cannot_weaken_or_fail_security_enforcement(self):
        """Exports and comparisons cannot fail a lane or weaken its preceding floor gate."""
        comparison = self.named_step(self.build_contracts, 'Compare already-observed dependencies with exact PR base')
        self.assertIn('\n        continue-on-error: true\n', comparison)
        submission = (WORKFLOW.parent / 'dependency-submission.yml').read_text()
        jobs = [self.build_contracts, self.compose_compiler, self.static_analysis, self.compile_tests,
                self.tests_job, self.secondary, submission]
        for job in jobs:
            verification = self.named_step(job, 'Verify selected dependency security floors')
            export = self.named_step(job, 'Export observed dependency inventory')
            self.assertNotIn('continue-on-error:', verification)
            self.assertNotIn('--inventory', verification)
            self.assertIn('scripts/verify_dependency_security.py', verification)
            self.assertIn('\n        continue-on-error: true\n', export)
            condition = "success() && matrix.phase != 'source-style'" if job == self.build_contracts else 'success()'
            self.assertIn(f'\n        if: {condition}\n', export)
            if job == self.build_contracts:
                self.assertIn(f'\n        if: {condition}\n', verification)
            self.assertIn('--inventory', export)
            self.assertLess(job.index(verification), job.index(export))

    def test_inventory_comparison_uses_tested_merge_parent_despite_stale_event_base(self):
        """Execute the production step against a merge whose master parent advanced after the event."""
        comparison = self.named_step(self.build_contracts, 'Compare already-observed dependencies with exact PR base')
        script = textwrap.dedent(comparison.split('        run: |\n', 1)[1])
        with tempfile.TemporaryDirectory() as directory:
            def git(*arguments):
                """Keep the synthetic merge graph entirely within this disposable fixture."""
                return subprocess.check_output(['git', '-C', directory, *arguments], text=True).strip()
            git('init', '-q')
            git('config', 'user.name', 'Fixture')
            git('config', 'user.email', 'fixture@example.invalid')
            git('config', 'commit.gpgsign', 'false')
            git('commit', '--allow-empty', '-qm', 'event base')
            stale = git('rev-parse', 'HEAD')
            git('commit', '--allow-empty', '-qm', 'newer master')
            parent = git('rev-parse', 'HEAD')
            merge = git('commit-tree', 'HEAD^{tree}', '-p', parent, '-p', stale, '-m', 'tested merge')
            git('update-ref', 'HEAD', merge)
            capture = Path(directory) / 'arguments.txt'
            result = subprocess.run(
                ['bash', '-eo', 'pipefail', '-c',
                 'python3() { printf "%s\\n" "$@" > "$COMPARISON_ARGUMENTS"; }\n' + script],
                cwd=directory, env={**os.environ, 'BASE_SHA': stale, 'BASE_ARTIFACT': 'fixture', 'CI_BASE_REF': 'develop',
                                    'COMPARISON_ARGUMENTS': str(capture)}, capture_output=True, text=True,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            arguments = capture.read_text().splitlines()
            self.assertEqual(arguments[arguments.index('--base-source') + 1], parent)
            self.assertEqual(arguments[arguments.index('--base-branch') + 1], 'develop')
            self.assertEqual(arguments[arguments.index('--after-source') + 1], merge)
            self.assertNotEqual(parent, stale)

    def test_fuzz_trigger_policy_runs_outside_filtered_fuzz_workflow(self):
        """A missing parser path cannot skip the policy check itself."""
        events = self.workflow.split('\non:\n', 1)[1].split('\nconcurrency:', 1)[0]
        self.assertIn('  pull_request:\n    branches: [master, develop]', events)
        self.assertNotIn('paths:', events)
        self.assertNotIn('paths-ignore:', events)
        # Only a verified same-content reuse may skip this job, never a path filter.
        self.assertEqual(re.findall(r'\n    if: .*', self.tooling_contracts.split('    steps:', 1)[0]),
                         ["\n    if: needs.changes.outputs.reuse != 'tree'"])
        step = self.named_step(self.tooling_contracts, 'Validate fuzz PR production triggers')
        self.assertNotIn('        if:', step)
        self.assertIn('python3 scripts/check_fuzz_pr_triggers.py\n', step)
        self.assertIn('python3 -m unittest scripts/test_check_fuzz_pr_triggers.py', step)
        self.assertNotIn('continue-on-error:', step)

    def test_compose_reports_run_independently_without_leaving_a_duplicate(self):
        """A full campaign measures Compose independently without duplicate compilation."""
        compile_step = self.named_step(
            self.compose_compiler,
            'Compile Compose metrics and stability reports',
        )
        self.assertIn(':app:compileStagingZapstoreReleaseKotlin', compile_step)
        self.assertIn('-Pwhitenoise.enableComposeCompilerReports=true', compile_step)
        self.assertIn(' --no-build-cache ', compile_step)
        self.assertIn(' --no-daemon ', compile_step)
        self.assertNotIn(':app:compileStagingZapstoreReleaseKotlin', self.build_contracts)
        self.assertIn('name: compose-compiler-reports', self.compose_compiler)
        self.assertIn('if-no-files-found: error', self.compose_compiler)
        self.assertIn('android-ci-gradle-profiles-compose-compiler', self.compose_compiler)

    def test_every_gradle_job_has_the_required_bootstrap(self):
        """Extracted jobs retain the same toolchain and artifact preparation."""
        required_steps = (
            'Checkout',
            'Configure MarmotKit cache directory',
            'Set up JDK 17',
            'Set up Gradle',
            'Read MarmotKit artifact pin',
            'Restore MarmotKit artifact',
        )
        for job_name, job in (
            ('build-contracts', self.build_contracts),
            ('compose-compiler', self.compose_compiler),
            ('static-analysis', self.static_analysis),
            ('compile-tests', self.compile_tests),
            ('tests', self.tests_job),
        ):
            for step_name in required_steps:
                with self.subTest(job=job_name, step=step_name):
                    self.named_step(job, step_name)

    def test_static_analysis_isolated_by_flavor_without_duplicating_singletons(self):
        """Both lint variants run concurrently while ktlint and detekt run once."""
        self.assertIn("name: Android lint (${{ matrix.flavor }})", self.static_analysis)
        self.assertIn('      fail-fast: false\n', self.static_analysis)
        self.assertIn(PR_PRIMARY_MATRIX, self.static_analysis)
        style = self.named_step(self.build_contracts, 'ktlint and detekt')
        lint = self.named_step(self.static_analysis, 'Android lint')
        self.assertIn("if: matrix.phase == 'tooling' || matrix.phase == 'source-style'", style)
        self.assertNotIn('\n        if:', lint)
        self.assertIn(':app:ktlintCheck :benchmark:ktlintCheck :app:detekt', style)
        self.assertNotIn(':app:ktlintCheck', self.static_analysis)
        self.assertNotIn(':app:detekt', self.static_analysis)
        self.assertIn(':app:lintDev${{ matrix.flavor }}Debug', lint)
        self.assertNotIn(':app:lintDevZapstoreDebug :app:lintDevPlayDebug', self.static_analysis)
        self.assertIn('android-ci-reports-static-analysis-${{ matrix.flavor }}', self.static_analysis)
        self.assertIn('android-ci-gradle-profiles-static-analysis-${{ matrix.flavor }}', self.static_analysis)
        self.assertIn('cache-read-only:', self.static_analysis)

    def test_source_style_runs_only_non_type_resolved_checks(self):
        """Execute source style without invoking app compilation or type-resolved detekt."""
        step = self.named_step(self.build_contracts, 'ktlint and detekt')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        for phase in ('source-style', 'tooling'):
            with self.subTest(phase=phase), tempfile.TemporaryDirectory() as directory:
                wrapper = Path(directory) / 'gradlew'
                wrapper.write_text('#!/bin/bash\nprintf "%s\\n" "$@"\n')
                wrapper.chmod(0o755)
                result = subprocess.run(['bash', '-c', script], cwd=directory,
                                        env={**os.environ, 'BUILD_PHASE': phase}, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                tasks = [argument for argument in result.stdout.splitlines() if argument.startswith(':')]
                expected = [':app:ktlintCheck', ':benchmark:ktlintCheck', ':app:detekt']
                if phase == 'tooling':
                    expected.append(':app:detektDevZapstoreDebug')
                self.assertEqual(tasks, expected)

    def test_pr_ktlint_scopes_to_changed_kotlin_files_unless_config_changes_or_non_pr(self):
        """PRs scope ktlint to changed Kotlin files; config edits and shared-branch/queue runs stay full."""
        step = self.named_step(self.build_contracts, 'ktlint and detekt')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        self.assertIn('CI_EVENT: ${{ github.event_name }}', step)
        self.assertIn('PR_BASE_SHA: ${{ needs.changes.outputs.pr_base }}', step)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runner_temp = root / 'runner-temp'
            runner_temp.mkdir()
            wrapper = root / 'gradlew'
            wrapper.write_text('#!/bin/bash\nprintf "%s\\n" "$@"\n')
            wrapper.chmod(0o755)
            git = ['git', '-C', str(root), '-c', 'user.name=Test', '-c', 'user.email=test@example.invalid',
                   '-c', 'commit.gpgsign=false']
            subprocess.run([*git, 'init', '-q'], check=True)
            (root / '.editorconfig').write_text('root = true\n')
            (root / 'settings.gradle.kts').write_text('rootProject.name = "wn"\n')
            (root / 'app/src/main/java').mkdir(parents=True)
            (root / 'benchmark').mkdir(parents=True)
            (root / 'app/gradle.lockfile').write_text('empty=\n')
            (root / 'benchmark/gradle.lockfile').write_text('empty=\n')
            (root / 'app/src/main/java/A.kt').write_text('class A\n')
            os.symlink('A.kt', root / 'app/src/main/java/Link.kt')
            subprocess.run([*git, 'add', '-A'], check=True)
            subprocess.run([*git, 'commit', '-qm', 'base'], check=True)
            base = subprocess.run([*git, 'rev-parse', 'HEAD'], check=True, capture_output=True, text=True).stdout.strip()

            # Case 1: PR changing ASCII, non-ASCII, and symlink-to-regular-file (type-change T) Kotlin files
            # passes NUL-delimited unquoted paths.
            (root / 'app/src/main/java/A.kt').write_text('class A { val x = 1 }\n')
            (root / 'app/src/main/java/État.kt').write_text('class Etat\n')
            (root / 'app/src/main/java/Link.kt').unlink()
            (root / 'app/src/main/java/Link.kt').write_text('class Link\n')
            subprocess.run([*git, 'add', '-A'], check=True)
            subprocess.run([*git, 'commit', '-qm', 'kt-only'], check=True)
            res = subprocess.run(
                ['bash', '-euo', 'pipefail', '-c', script],
                cwd=root,
                env={**os.environ, 'BUILD_PHASE': 'tooling', 'CI_EVENT': 'pull_request',
                     'PR_BASE_SHA': base, 'RUNNER_TEMP': str(runner_temp)},
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            flag = f'-Pwhitenoise.ktlintChangedFilesFile={runner_temp}/ktlint-changed-files.txt'
            self.assertIn(flag, res.stdout.splitlines())
            changed_entries = [
                entry for entry in (runner_temp / 'ktlint-changed-files.txt').read_bytes().decode('utf-8').split('\x00')
                if entry
            ]
            self.assertEqual(
                changed_entries,
                ['app/src/main/java/A.kt', 'app/src/main/java/Link.kt', 'app/src/main/java/État.kt'],
            )

            # Case 2: Non-PR events (push, merge_group, schedule) never scope ktlint.
            for event in ('push', 'merge_group', 'schedule'):
                res = subprocess.run(
                    ['bash', '-euo', 'pipefail', '-c', script],
                    cwd=root,
                    env={**os.environ, 'BUILD_PHASE': 'tooling', 'CI_EVENT': event,
                         'PR_BASE_SHA': base, 'RUNNER_TEMP': str(runner_temp)},
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertNotIn('-Pwhitenoise.ktlintChangedFilesFile=', res.stdout)

            # Case 3: PR touching a nested .editorconfig falls back to full ktlint.
            (root / 'app/src/main/.editorconfig').write_text('[*.kt]\nmax_line_length = 120\n')
            subprocess.run([*git, 'add', '-A'], check=True)
            subprocess.run([*git, 'commit', '-qm', 'nested-editorconfig'], check=True)
            res = subprocess.run(
                ['bash', '-euo', 'pipefail', '-c', script],
                cwd=root,
                env={**os.environ, 'BUILD_PHASE': 'tooling', 'CI_EVENT': 'pull_request',
                     'PR_BASE_SHA': base, 'RUNNER_TEMP': str(runner_temp)},
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertNotIn('-Pwhitenoise.ktlintChangedFilesFile=', res.stdout)

            # Case 4: Configuration-only PRs changing root .editorconfig, settings.gradle.kts,
            # or ktlint classpath lockfiles fall back to full ktlint even with no Kotlin edits.
            for config_path, contents in (
                ('.editorconfig', 'root = true\nmax_line_length = 120\n'),
                ('settings.gradle.kts', 'rootProject.name = "wn-updated"\n'),
                ('app/gradle.lockfile', 'com.pinterest.ktlint:ktlint-cli:1.5.0=ktlint\n'),
                ('benchmark/gradle.lockfile', 'com.pinterest.ktlint:ktlint-cli:1.5.0=ktlint\n'),
            ):
                subprocess.run([*git, 'reset', '--hard', '-q', base], check=True)
                (root / config_path).write_text(contents)
                subprocess.run([*git, 'add', '-A'], check=True)
                subprocess.run([*git, 'commit', '-qm', f'config-only-{config_path}'], check=True)
                res = subprocess.run(
                    ['bash', '-euo', 'pipefail', '-c', script],
                    cwd=root,
                    env={**os.environ, 'BUILD_PHASE': 'tooling', 'CI_EVENT': 'pull_request',
                         'PR_BASE_SHA': base, 'RUNNER_TEMP': str(runner_temp)},
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertNotIn('-Pwhitenoise.ktlintChangedFilesFile=', res.stdout, config_path)

    def test_unit_deadline_reserves_early_failure_artifact_upload(self):
        """Unit tests clamp their 27m step budget against the 43m job deadline so upload always gets 5m."""
        self.assertIn('timeout-minutes: 48', self.tests_job)
        anchor = self.named_step(self.tests_job, 'Reserve unit-test job deadline')
        self.assertIn('JOB_DEADLINE_MONOTONIC=', anchor)
        self.assertIn('time.monotonic() + 43 * 60', anchor)
        self.assertLess(self.tests_job.index('      - name: Reserve unit-test job deadline'),
                        self.tests_job.index('      - name: Checkout'))
        unit = self.named_step(self.tests_job, 'Unit tests')
        self.assertIn('timeout-minutes: 30', unit)
        self.assertIn('UNIT_TEST_DEADLINE_MONOTONIC=', unit)
        self.assertIn('min(time.monotonic() + 27 * 60, float(os.environ["JOB_DEADLINE_MONOTONIC"]))', unit)
        self.assertLess(unit.index('UNIT_TEST_DEADLINE_MONOTONIC='),
                        unit.index('python3 scripts/run_unit_tests_with_diagnostics.py --'))
        self.assertIn('python3 scripts/run_unit_tests_with_diagnostics.py --', unit)
        self.assertIn('--no-daemon', unit)
        self.assertNotIn('continue-on-error', unit)
        upload = self.named_step(self.tests_job, 'Upload reports')
        self.assertIn('if: always()', upload)
        self.assertIn('timeout-minutes: 3', upload)
        self.assertIn('app/build/outputs/roborazzi/', upload)
        self.assertIn('app/build/reports/', upload)
        self.assertIn('app/build/test-results/', upload)
        self.assertIn('build/reports/profile/', upload)
        self.assertIn('scripts/test_unit_test_diagnostics.py', self.workflow)
        self.assertEqual(self.tests_job.count('      - name: Upload reports\n'), 1)
        self.assertLess(self.tests_job.index('      - name: Unit tests'),
                        self.tests_job.index('      - name: Upload reports'))

    def test_lint_deadline_leaves_diagnostics_before_each_event_timeout(self):
        """Lint clamps its step budget against the pre-checkout job deadline so reports always survive."""
        nightly = "(github.event_name == 'schedule' || github.event_name == 'workflow_dispatch')"
        header = self.static_analysis.split('    steps:', 1)[0]
        self.assertIn(f'timeout-minutes: ${{{{ {nightly} && 102 || 62 }}}}', header)
        anchor = self.named_step(self.static_analysis, 'Reserve lint job deadline')
        self.assertIn(f'JOB_BUDGET_MINUTES: ${{{{ {nightly} && 97 || 57 }}}}', anchor)
        self.assertIn('JOB_DEADLINE_MONOTONIC=', anchor)
        self.assertLess(self.static_analysis.index('      - name: Reserve lint job deadline'),
                        self.static_analysis.index('      - name: Checkout'))
        lint = self.named_step(self.static_analysis, 'Android lint')
        self.assertIn(f'timeout-minutes: ${{{{ {nightly} && 88 || 48 }}}}', lint)
        self.assertIn(f'LINT_TEST_SOURCES: ${{{{ {nightly[1:-1]} }}}}', lint)
        self.assertIn(f'LINT_BUDGET_MINUTES: ${{{{ {nightly} && 85 || 45 }}}}', lint)
        self.assertIn('UNIT_TEST_DEADLINE_MONOTONIC=', lint)
        self.assertIn(
            'min(time.monotonic() + int(os.environ["LINT_BUDGET_MINUTES"]) * 60, float(os.environ["JOB_DEADLINE_MONOTONIC"]))',
            lint,
        )
        self.assertLess(lint.index('UNIT_TEST_DEADLINE_MONOTONIC='),
                        lint.index('python3 scripts/run_unit_tests_with_diagnostics.py --'))
        self.assertIn('python3 scripts/run_unit_tests_with_diagnostics.py --', lint)
        self.assertIn('--max-workers=1', lint)
        self.assertIn('-Pkotlin.compiler.execution.strategy=in-process', lint)
        self.assertIn('-Xmx10g', lint)
        self.assertIn('-XX:+UseG1GC', lint)
        self.assertIn('-XX:ReservedCodeCacheSize=512m', lint)
        self.assertIn('-Didea.max.intellisense.filesize=8192', lint)
        upload = self.named_step(self.static_analysis, 'Upload reports')
        self.assertIn('        if: failure()\n', upload)
        self.assertIn('timeout-minutes: 3', upload)
        self.assertIn('app/build/reports/', upload)

    def test_compile_deadline_reserves_early_failure_artifact_upload(self):
        """Test-source compilation clamps its 25-minute budget against the job deadline so reports survive."""
        self.assertIn("needs.changes.outputs.full_matrix != 'true' && 56 || 42", self.compile_tests)
        anchor = self.named_step(self.compile_tests, 'Reserve compile job deadline')
        self.assertIn("JOB_BUDGET_MINUTES: ${{ github.base_ref == 'develop' && needs.changes.outputs.full_matrix != 'true' && 51 || 37 }}", anchor)
        self.assertIn('JOB_DEADLINE_MONOTONIC=', anchor)
        self.assertLess(self.compile_tests.index('      - name: Reserve compile job deadline'),
                        self.compile_tests.index('      - name: Checkout'))
        step = self.named_step(self.compile_tests, 'Compile main and test source sets')
        self.assertIn('timeout-minutes: 28', step)
        self.assertIn('UNIT_TEST_DEADLINE_MONOTONIC=', step)
        self.assertIn('min(time.monotonic() + 25 * 60, float(os.environ["JOB_DEADLINE_MONOTONIC"]))', step)
        self.assertLess(step.index('UNIT_TEST_DEADLINE_MONOTONIC='),
                        step.index('python3 scripts/run_unit_tests_with_diagnostics.py --'))
        # Without this export the supervisor never records a slow compile.
        self.assertIn('export SLOW_BUILD_RECORD_AFTER_SECONDS=900', step)
        self.assertLess(step.index('export SLOW_BUILD_RECORD_AFTER_SECONDS='),
                        step.index('python3 scripts/run_unit_tests_with_diagnostics.py --'))
        self.assertIn('python3 scripts/run_unit_tests_with_diagnostics.py --', step)
        self.assertIn('-I scripts/compile-task-timings.init.gradle', step)
        init_script = (ROOT / 'scripts/compile-task-timings.init.gradle').read_text()
        self.assertIn('app/build/reports/unit-test-diagnostics/task-timings.jsonl', init_script)
        self.assertIn('OperationCompletionListener', init_script)
        self.assertIn('onTaskCompletion', init_script)
        self.assertIn('TaskFinishEvent', init_script)
        self.assertIn('TaskSkippedResult', init_script)
        self.assertNotIn('gradle.taskGraph.beforeTask', init_script)
        self.assertNotIn('gradle.taskGraph.afterTask', init_script)
        self.assertIn('--profile', step)
        self.assertIn('--no-daemon', step)
        self.assertNotIn('continue-on-error', step)
        upload = self.named_step(self.compile_tests, 'Upload reports')
        self.assertIn('        if: failure()\n', upload)
        self.assertIn('timeout-minutes: 3', upload)
        self.assertIn('app/build/reports/', upload)
        self.assertIn('build/reports/profile/', upload)
        self.assertLess(self.compile_tests.index('      - name: Compile main and test source sets'),
                        self.compile_tests.index('      - name: Upload reports'))
        profiles = self.named_step(self.compile_tests, 'Upload Gradle timing reports')
        self.assertIn('        if: always()\n', profiles)
        self.assertIn('build/reports/profile/', profiles)

    def test_delayed_setup_clamps_gradle_deadlines_to_preserve_report_upload(self):
        """Delayed checkout/setup clamps unit, lint, compile, and changed-JVM deadlines to leave 5m for upload."""
        cases = (
            (self.tests_job, 'Unit tests', 48 * 60, 43 * 60, 27 * 60, 20.5 * 60, {}),
            (self.static_analysis, 'Android lint', 62 * 60, 57 * 60, 45 * 60, 16.5 * 60, {'LINT_BUDGET_MINUTES': '45'}),
            (self.static_analysis, 'Android lint', 102 * 60, 97 * 60, 85 * 60, 16.5 * 60, {'LINT_BUDGET_MINUTES': '85'}),
            (self.compile_tests, 'Compile main and test source sets', 42 * 60, 37 * 60, 25 * 60, 15 * 60, {}),
            (self.compile_tests, 'Compile main and test source sets', 56 * 60, 51 * 60, 25 * 60, 30 * 60, {}),
        )
        for job_block, step_name, job_timeout_s, job_budget_s, step_budget_s, delayed_setup_s, extra_env in cases:
            step = self.named_step(job_block, step_name)
            line = next(
                l.strip() for l in step.splitlines()
                if l.strip().startswith('UNIT_TEST_DEADLINE_MONOTONIC=')
            )
            # Execute the real workflow expression for both normal (60s) and delayed setup.
            for setup_s, expect_clamped in ((60.0, False), (delayed_setup_s, True)):
                now = time.monotonic()
                job_start = now - setup_s
                job_deadline = job_start + job_budget_s
                res = subprocess.run(
                    ['bash', '-euo', 'pipefail', '-c', f'{line}; printf "%s" "$UNIT_TEST_DEADLINE_MONOTONIC"'],
                    env={**os.environ, **extra_env, 'JOB_DEADLINE_MONOTONIC': str(job_deadline)},
                    capture_output=True, text=True, check=True, timeout=10,
                )
                effective = float(res.stdout)
                job_end = job_start + job_timeout_s
                remaining_for_upload = job_end - effective
                # At least 300s (5m) must survive for supervisor diagnostics (30s) + cleanup (35s) + upload (3m).
                self.assertGreaterEqual(remaining_for_upload, 299.0, (step_name, setup_s))
                if expect_clamped:
                    self.assertAlmostEqual(effective, job_deadline, delta=2.0, msg=(step_name, setup_s))
                else:
                    self.assertAlmostEqual(effective, now + step_budget_s, delta=5.0, msg=(step_name, setup_s))

        # Changed-JVM verification on the 56m/51m non-full develop lane reuses JOB_DEADLINE_MONOTONIC
        # for both Robolectric prefetch and the supervisor deadline.
        job_start = 1000.0
        job_deadline = job_start + 51 * 60
        job_end = job_start + 56 * 60
        # Normal finish at 15m: full 16m step budget, 240s internal prefetch budget, and 300s outer timeout.
        normal_now = job_start + 15 * 60
        normal_deadline = effective_deadline(normal_now, job_deadline_env=str(job_deadline))
        self.assertEqual(normal_deadline, normal_now + 16 * 60)
        self.assertEqual(prefetch_budgets(normal_now, normal_deadline), (240, 300.0))
        # Setup + compile consumed 40m: clamped to 51m (leaving 5m before 56m) while prefetch keeps full 240s/300s.
        delayed_now = job_start + 40 * 60
        delayed_deadline = effective_deadline(delayed_now, job_deadline_env=str(job_deadline))
        self.assertEqual(delayed_deadline, job_deadline)
        self.assertEqual(job_end - delayed_deadline, 300.0)
        self.assertEqual(prefetch_budgets(delayed_now, delayed_deadline), (240, 300.0))
        # Setup + compile consumed 49m: internal prefetch budget clamps to 105s (15s below the 120s outer timeout)
        # so prefetch-robolectric-android-all.sh cleans up its own process groups and temp dir before Python times out.
        tight_now = job_start + 49 * 60
        tight_deadline = effective_deadline(tight_now, job_deadline_env=str(job_deadline))
        self.assertEqual(prefetch_budgets(tight_now, tight_deadline), (105, 120.0))
        # Too little remaining time for prefetch's [2..240] budget + 15s cleanup headroom fails closed.
        for remaining in (0.0, 16.0):
            with self.assertRaises(SystemExit):
                prefetch_budgets(job_deadline - remaining, job_deadline)

    def test_run_changed_jvm_tests_main_forwards_clamped_prefetch_and_supervisor_deadlines(self):
        """run_changed_jvm_tests.main() forwards the 105s prefetch budget, 120s timeout, and 120s job deadline."""
        from unittest import mock
        import scripts.run_changed_jvm_tests as changed_runner
        fixed_now = 1000.0
        job_deadline = fixed_now + 120.0
        recorded_calls = []

        def fake_run(cmd, **kwargs):
            recorded_calls.append((cmd, kwargs))
            return subprocess.CompletedProcess(cmd, 0)

        with mock.patch.object(sys, 'argv', ['run_changed_jvm_tests.py', '--base', 'a' * 40, '--flavor', 'Play']), \
             mock.patch.dict(os.environ, {'JOB_DEADLINE_MONOTONIC': str(job_deadline)}, clear=False), \
             mock.patch.object(changed_runner.time, 'monotonic', return_value=fixed_now), \
             mock.patch.object(changed_runner.subprocess, 'check_output', return_value='b' * 40), \
             mock.patch.object(changed_runner, 'complete_diff', return_value=b'M\0app/src/test/SampleTest.kt\0'), \
             mock.patch.object(changed_runner, 'supplemental_campaigns_diff', return_value=False), \
             mock.patch.object(changed_runner, 'changed_jvm_tests', return_value={'Play': ['dev.ipf.SampleTest'], 'Zapstore': []}), \
             mock.patch.object(changed_runner, 'case_outcomes', return_value={'dev.ipf.SampleTest#ok': {'passed'}}), \
             mock.patch.object(changed_runner.subprocess, 'run', side_effect=fake_run):
            changed_runner.main()

        self.assertEqual(len(recorded_calls), 2)
        prefetch_cmd, prefetch_kwargs = recorded_calls[0]
        self.assertEqual(prefetch_cmd, ['./scripts/prefetch-robolectric-android-all.sh'])
        self.assertEqual(prefetch_kwargs.get('timeout'), 120.0)
        self.assertIsNotNone(prefetch_kwargs.get('env'))
        self.assertEqual(prefetch_kwargs['env'].get('ROBOLECTRIC_PREFETCH_BUDGET_SECONDS'), '105')
        supervisor_cmd, supervisor_kwargs = recorded_calls[1]
        self.assertEqual(supervisor_cmd[:3], ['python3', 'scripts/run_unit_tests_with_diagnostics.py', '--'])
        self.assertEqual(supervisor_kwargs['env'].get('UNIT_TEST_DEADLINE_MONOTONIC'), str(job_deadline))

    def test_fixture_watchdog_reaps_stalled_wrapper_without_orphan_children(self):
        """A stalled synthetic wrapper is reaped by the supervisor deadline before the fixture watchdog."""
        if not Path('/proc/self/task').exists():
            self.skipTest('supervisor subreaper requires Linux /proc')
        step = self.named_step(self.tests_job, 'Unit tests')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1]).replace('${{ matrix.flavor }}', 'Zapstore')
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            child_pid_file = root / 'child.pid'
            wrapper = root / 'gradlew'
            wrapper.write_text(
                '#!/bin/bash\n'
                'sleep 60 &\n'
                f'printf "%s" "$!" > {shlex.quote(str(child_pid_file))}\n'
                'wait\n'
            )
            wrapper.chmod(0o755)
            supervisor = root / 'scripts' / 'run_unit_tests_with_diagnostics.py'
            supervisor.parent.mkdir(parents=True, exist_ok=True)
            supervisor.write_bytes((ROOT / 'scripts/run_unit_tests_with_diagnostics.py').read_bytes())
            res = subprocess.run(
                ['bash', '-euo', 'pipefail', '-c', script],
                cwd=root, capture_output=True, text=True, timeout=45,
                env={**os.environ, 'CI_PRECHECK': 'false', 'ORG_GRADLE_PROJECT_ciTestShard': '1',
                     'ORG_GRADLE_PROJECT_ciTestShardCount': '6', 'PR_BASE_SHA': '0' * 40,
                     'RUNNER_TEMP': str(root), 'JOB_DEADLINE_MONOTONIC': str(time.monotonic() + 3.0)},
            )
            self.assertEqual(res.returncode, 124, res.stderr)
            meta = json.loads((root / 'app/build/reports/unit-test-diagnostics/invocation.json').read_text())
            self.assertEqual(meta['result'], 'deadline_expired')
            child_pid = int(child_pid_file.read_text().strip())
            with self.assertRaises(ProcessLookupError):
                os.kill(child_pid, 0)

    def test_checkouts_bound_fetch_time_and_retry_cleanly(self):
        """Every Android CI checkout bounds fetch stalls to 5 minutes and retries once on a clean workspace."""
        jobs_section = self.workflow.split('\njobs:\n', 1)[1]
        job_names = re.findall(r'^  ([a-z][a-z-]*):\n', jobs_section, re.MULTILINE)
        checked_jobs = []
        cleanup_scripts = set()
        for job_name in job_names:
            job = self.job_block(self.workflow, job_name)
            if 'actions/checkout@' not in job:
                continue
            checked_jobs.append(job_name)
            steps_body = job.split('    steps:\n', 1)[1]
            raw_steps = re.split(r'(?m)(?=^      - )', steps_body)
            steps = [step for step in raw_steps if step.startswith('      - ')]
            checkout_indices = [idx for idx, step in enumerate(steps) if 'uses: actions/checkout@' in step]
            self.assertEqual(len(checkout_indices), 2, f'{job_name} should have attempt + retry checkout')
            first_idx, retry_idx = checkout_indices
            self.assertEqual(retry_idx, first_idx + 2, f'{job_name} should clean workspace between checkouts')
            first, clean, retry = steps[first_idx], steps[first_idx + 1], steps[retry_idx]
            self.assertIn('      - name: Checkout\n', first, job_name)
            self.assertIn('        id: checkout\n', first, job_name)
            self.assertIn('        continue-on-error: true\n', first, job_name)
            self.assertIn('        timeout-minutes: 5\n', first, job_name)
            self.assertIn('      - name: Clean workspace before checkout retry\n', clean, job_name)
            self.assertIn("        if: steps.checkout.outcome == 'failure'\n", clean, job_name)
            self.assertNotIn('continue-on-error', clean, job_name)
            self.assertIn('      - name: Checkout (retry)\n', retry, job_name)
            self.assertIn("        if: steps.checkout.outcome == 'failure'\n", retry, job_name)
            self.assertIn('        timeout-minutes: 5\n', retry, job_name)
            self.assertNotIn('continue-on-error', retry, job_name)
            first_tail = '\n'.join(
                line for line in first.split('        uses: ', 1)[1].splitlines()
                if line.strip() and not line.lstrip().startswith('#')
            )
            retry_tail = '\n'.join(
                line for line in retry.split('        uses: ', 1)[1].splitlines()
                if line.strip() and not line.lstrip().startswith('#')
            )
            self.assertEqual(retry_tail, first_tail, job_name)
            self.assertIn('persist-credentials: false', first_tail, job_name)
            cleanup_scripts.add(textwrap.dedent(clean.split('        run: |\n', 1)[1]))
        self.assertEqual(len(checked_jobs), 10)
        # Every checkout job must share the exact same cleanup script before we test it once.
        self.assertEqual(len(cleanup_scripts), 1, 'All checkout jobs must use identical cleanup commands')
        cleanup_script = next(iter(cleanup_scripts))
        # Execute the real cleanup step on a workspace with .git/index.lock and read-only paths.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            git_dir = root / '.git'
            git_dir.mkdir()
            (git_dir / 'index.lock').write_text('stale')
            locked_dir = root / 'ro-dir'
            locked_dir.mkdir()
            locked_file = locked_dir / 'pack.idx'
            locked_file.write_text('partial')
            locked_file.chmod(0o444)
            locked_dir.chmod(0o555)
            res = subprocess.run(['bash', '-euo', 'pipefail', '-c', cleanup_script],
                                 cwd=root, capture_output=True, text=True, check=False, timeout=10)
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertEqual(list(root.iterdir()), [])

    def test_full_unit_suite_verifies_goldens_and_is_reused_by_coverage(self):
        """Coverage merges every shard's report instead of rerunning the suite."""
        unit_tests = self.named_step(self.tests_job, 'Unit tests')
        self.assertIn('-Proborazzi.test.verify=true', unit_tests)
        self.assertIn(':app:testDev${{ matrix.flavor }}DebugUnitTest', unit_tests)
        self.assertIn('        id: unit_tests\n', unit_tests)
        self.assertIn(':app:koverGenerateArtifactDevZapstoreDebug', unit_tests)
        self.assertNotIn('verifyRoborazziDev', self.tests_job)
        self.assertNotIn("--tests '", self.tests_job)
        for name in ('Coverage gate (Kover)', 'Coverage report (Kover)'):
            self.assertNotIn(f'      - name: {name}\n', self.tests_job)
        self.assertIn("ORG_GRADLE_PROJECT_ciTestShard: ${{ matrix.shard }}", self.tests_job)
        self.assertIn("ORG_GRADLE_PROJECT_ciTestShardCount: '6'", self.tests_job)
        self.assertIn('        shard: [0, 1, 2, 3, 4, 5]\n', self.tests_job)
        self.assertIn('kover-binary-Zapstore-${{ matrix.shard }}', self.tests_job)
        self.assertIn('scripts/kover_class_outputs.py pack', self.tests_job)
        header = self.coverage.split('    steps:', 1)[0]
        self.assertIn('    needs: [changes, tests]\n', header)
        self.assertNotIn('precheck', header)
        coverage = self.named_step(self.coverage, 'Coverage gate and report (Kover)')
        for task in (':app:koverVerifyDevZapstoreDebug', ':app:koverXmlReportDevZapstoreDebug',
                     ':app:koverHtmlReportDevZapstoreDebug', '-x :app:testDevZapstoreDebugUnitTest',
                     '-x :app:compileDevZapstoreDebugKotlin', '-Proborazzi.test.verify=true',
                     '-Pwhitenoise.koverShardReportsDir=', '--no-daemon'):
            self.assertIn(task, coverage)
        restore = self.named_step(self.coverage, 'Restore shard coverage inputs')
        self.assertIn('for shard in 0 1 2 3 4 5; do', restore)
        shards_match = re.search(r'^\s+shard: \[([0-9, ]+)\]\n', self.tests_job, re.MULTILINE)
        self.assertIsNotNone(shards_match)
        workflow_shards = [int(value.strip()) for value in shards_match.group(1).split(',')]
        self.assertEqual(workflow_shards, list(range(UNIT_SHARD_COUNT)))
        self.assertIn(f"ORG_GRADLE_PROJECT_ciTestShardCount: '{len(workflow_shards)}'", self.tests_job)
        self.assertIn(f"for shard in {' '.join(str(shard) for shard in workflow_shards)}; do", restore)
        expected_unit_shards = {
            f'Unit tests and screenshots ({flavor}, shard {shard})'
            for flavor in ('Play', 'Zapstore') for shard in workflow_shards
        }
        self.assertEqual(FULL_UNIT_SHARDS, expected_unit_shards)
        self.assertTrue(expected_unit_shards <= FULL_TEST_JOBS)
        self.assertIn('scripts/kover_class_outputs.py unpack', restore)
        self.assertIn('whitenoise.koverShardReportsDir', self.app_build)
        self.assertIn('scripts/test_kover_class_outputs.py', self.tooling_contracts)
        self.assertIn('testDevZapstoreDebugUnitTest', self.app_build)
        self.assertIn('testDevPlayDebugUnitTest', self.app_build)
        self.assertIn('files(layout.projectDirectory.dir("src/test/snapshots").asFileTree)', self.app_build)
        self.assertIn('withPropertyName("roborazziSnapshots")', self.app_build)
        self.assertIn('withPathSensitivity(PathSensitivity.RELATIVE)', self.app_build)

    def test_coverage_floor_failure_still_writes_the_reports(self):
        """A failed coverage floor still lets Gradle write the XML and HTML reports the upload step publishes."""
        coverage = self.named_step(self.coverage, 'Coverage gate and report (Kover)')
        self.assertIn('--continue', coverage)
        upload = self.named_step(self.coverage, 'Upload coverage report')
        self.assertIn('if: always()', upload)
        self.assertIn('app/build/reports/kover/', upload)

    def test_teardown_floor_reuses_report_and_propagates_report_failure(self):
        floor = self.named_step(self.coverage, 'Runtime listener and viewport restoration coverage floors')
        self.assertIn("!github.event.pull_request.draft || needs.changes.outputs.full_matrix == 'true'", floor)
        self.assertNotIn('always()', floor)
        self.assertIn('scripts/check_runtime_listener_coverage.py', floor)
        self.assertIn('app/build/reports/kover/reportDevZapstoreDebug.xml', floor)
        self.assertNotIn('continue-on-error:', floor)
        self.assertNotIn('./gradlew', floor)
        self.assertLess(self.coverage.index('      - name: Coverage gate and report (Kover)'),
                        self.coverage.index('      - name: Runtime listener and viewport'))

    def test_viewport_floor_reuses_the_required_full_suite_report(self):
        floor = self.named_step(self.coverage, 'Runtime listener and viewport restoration coverage floors')
        self.assertIn('scripts/check_viewport_restoration_coverage.py', floor)
        self.assertNotIn('continue-on-error:', floor)
        self.assertNotIn('./gradlew', floor)
        self.assertIn('scripts/test_check_viewport_restoration_coverage.py', self.tooling_contracts)

    def test_full_suite_compares_every_committed_golden(self):
        """Both full suites must prove complete golden coverage without filters (see the precheck test)."""
        self.assertIn(PR_PRIMARY_MATRIX, self.tests_job)
        self.assertNotIn('verifyRoborazziDev', self.workflow)
        self.assertIn('app/build/test-results/roborazzi/dev${{ matrix.flavor }}Debug/results-summary.json',
                      self.named_step(self.tests_job, 'Upload shard golden comparison evidence'))
        step = self.named_step(self.coverage, 'Require every committed screenshot golden to be compared')
        self.assertIn('--results "${summaries[@]}"', step)
        self.assertIn('No $flavor shard produced a screenshot summary', step)
        self.assertNotIn('continue-on-error:', step)
        self.assertNotIn('        if:', step)
        static = self.named_step(self.tooling_contracts, 'Check committed screenshot golden owners')
        self.assertNotIn('        if:', static)
        self.assertIn('python3 -m unittest scripts/test_check_screenshot_baseline_owners.py', static)
        self.assertIn('python3 scripts/check_screenshot_baseline_owners.py\n', static)

    def test_instrumented_dispatch_tooling_runs_without_an_emulator(self):
        """The dispatcher and required-case parser tests run in the fast tooling phase."""
        step = self.named_step(self.tooling_contracts, 'Test instrumented dispatch and required cases')
        self.assertNotIn('        if:', step)
        self.assertIn('python3 -m unittest scripts/test_run_android_instrumented_dispatch.py', step)
        self.assertIn('python3 -m unittest scripts/test_check_instrumented_required_cases.py', step)

    def test_queue_trigger_and_revision_are_distinct_from_pr_runs(self):
        """Use the merge group's own base and head for CI classification."""
        self.assertIn('  merge_group:\n    types: [checks_requested]\n', self.workflow)
        self.assertIn('github.event.merge_group.base_sha ||', self.changes)
        self.assertIn('github.event.merge_group.head_sha ||', self.changes)
        self.assertIn('ref: ${{ github.sha }}', self.changes)

    def test_queue_aggregate_requires_real_successful_jobs(self):
        outcomes = self.successful_outcomes('merge_group')
        self.assertEqual(self.run_gate(outcomes, 'merge_group').returncode, 0)
        for dependency in self.dependencies:
            if dependency == 'secondary-variant':
                continue  # The queue runs both full variants instead.
            if dependency == 'compose-compiler':
                continue  # Compose reports run after merge, on master and nightly.
            for result in ['failure', 'cancelled', 'skipped']:
                bad = self.successful_outcomes('merge_group')
                bad[dependency]['result'] = result
                with self.subTest(dependency=dependency, result=result):
                    self.assertNotEqual(self.run_gate(bad, 'merge_group').returncode, 0)

    def test_queue_rejects_documentation_shortcut(self):
        outcomes = self.successful_outcomes('merge_group')
        outcomes['changes']['outputs'].update(docs_only='true', supplemental_campaigns='false')
        for name in self.dependencies:
            if name not in {'changes', 'tooling-contracts'}:
                outcomes[name]['result'] = 'skipped'
        self.assertNotEqual(self.run_gate(outcomes, 'merge_group').returncode, 0)
        for name in ['changes', 'tooling-contracts']:
            bad = json.loads(json.dumps(outcomes))
            bad[name]['result'] = 'failure'
            self.assertNotEqual(self.run_gate(bad, 'merge_group').returncode, 0)
        self.assertNotEqual(self.run_gate(outcomes, 'push').returncode, 0)

    def reused_outcomes(self, base, kind, kept=('changes',)):
        """Copy outcomes in which a verified result replaced every job except the kept ones."""
        outcomes = json.loads(json.dumps(base))
        outcomes['changes']['outputs'].update(reuse=kind, reuse_run='11', tree='a' * 40)
        for job in outcomes:
            outcomes[job]['result'] = 'success' if job in kept else 'skipped'
        return outcomes

    def test_tree_reuse_accepts_only_the_exact_skip_set(self):
        """A reused PR tree skips every job except the classifier, and no other outcome passes."""
        cases = [('pull_request', self.precheck_outcomes(), 'merge-queue'),
                 ('pull_request', self.successful_outcomes('merge_group'), '')]
        for event, base, mode in cases:
            outcomes = self.reused_outcomes(base, 'tree')
            with self.subTest(event=event, mode=mode):
                self.assertEqual(self.run_gate(outcomes, event, mode=mode).returncode, 0)
                for job in self.dependencies:
                    for result in ('failure', 'cancelled', 'skipped' if job == 'changes' else 'success'):
                        bad = json.loads(json.dumps(outcomes))
                        bad[job]['result'] = result
                        self.assertNotEqual(self.run_gate(bad, event, mode=mode).returncode, 0, (job, result))

    PUSH_KEPT = ('changes', 'tooling-contracts', 'build-contracts')

    def test_push_reuse_still_runs_cache_writers_the_guide_lint_and_risky_compose_reports(self):
        """A reused push skips the unit suites but keeps cache writers, the guide, lint when needed and Compose reports."""
        for campaigns, compose in (('true', 'success'), ('false', 'skipped')):
            for lint in ('true', 'false'):
                base = self.successful_outcomes('push')
                base['changes']['outputs'].update(supplemental_campaigns=campaigns, lint_writer=lint)
                kept = self.PUSH_KEPT + (('compose-compiler',) if compose == 'success' else ()) + (
                    ('static-analysis',) if lint == 'true' else ())
                outcomes = self.reused_outcomes(base, 'push', kept)
                with self.subTest(campaigns=campaigns, lint=lint):
                    self.assertEqual(self.run_gate(outcomes, 'push').returncode, 0)
                    for job in self.dependencies:
                        for result in ('failure', 'cancelled', 'skipped' if outcomes[job]['result'] == 'success' else 'success'):
                            bad = json.loads(json.dumps(outcomes))
                            bad[job]['result'] = result
                            self.assertNotEqual(self.run_gate(bad, 'push').returncode, 0, (campaigns, lint, job, result))

    def test_reuse_needs_a_recorded_run_and_a_matching_context(self):
        """A reuse claim without a numeric run, or in the wrong event or lane, is rejected."""
        tree = self.reused_outcomes(self.successful_outcomes('merge_group'), 'tree')
        push = self.reused_outcomes(self.successful_outcomes('push'), 'push', self.PUSH_KEPT + ('compose-compiler',))
        self.assertEqual(self.run_gate(tree, 'pull_request').returncode, 0)
        self.assertNotEqual(self.run_gate(tree, 'pull_request', base='develop').returncode, 0)
        for bad_run in ('', 'abc', '12x', None):
            for outcomes, event in ((tree, 'pull_request'), (push, 'push')):
                changed = json.loads(json.dumps(outcomes))
                changed['changes']['outputs']['reuse_run'] = bad_run
                self.assertNotEqual(self.run_gate(changed, event).returncode, 0, (bad_run, event))
        for value in ('', 'TREE', 'all', None):
            changed = json.loads(json.dumps(tree))
            changed['changes']['outputs']['reuse'] = value
            self.assertNotEqual(self.run_gate(changed, 'pull_request').returncode, 0, value)
        # The queue never accepts a reused pull request result, whatever the outputs claim.
        for event in ('merge_group', 'push', 'schedule', 'workflow_dispatch'):
            self.assertNotEqual(self.run_gate(tree, event).returncode, 0, event)
        for event in ('pull_request', 'merge_group', 'schedule', 'workflow_dispatch'):
            self.assertNotEqual(self.run_gate(push, event).returncode, 0, event)
        # The lint-writer claim must be well formed and only a reused push may make it.
        for value in ('', 'yes', None):
            changed = json.loads(json.dumps(push))
            changed['changes']['outputs']['lint_writer'] = value
            self.assertNotEqual(self.run_gate(changed, 'push').returncode, 0, value)
        for outcomes, event in ((tree, 'pull_request'), (self.successful_outcomes('merge_group'), 'merge_group')):
            changed = json.loads(json.dumps(outcomes))
            changed['changes']['outputs']['lint_writer'] = 'true'
            self.assertNotEqual(self.run_gate(changed, event).returncode, 0, event)
        # A draft run never reuses, and neither does the documentation shortcut or an unselected lane.
        self.assertNotEqual(self.run_gate(self.reused_outcomes(self.successful_outcomes('merge_group'), 'tree'),
                                          draft='true').returncode, 0)
        docs = json.loads(json.dumps(tree))
        docs['changes']['outputs'].update(docs_only='true', supplemental_campaigns='false')
        self.assertNotEqual(self.run_gate(docs, 'pull_request').returncode, 0)
        legacy = self.reused_outcomes(self.successful_outcomes(), 'tree')
        self.assertNotEqual(self.run_gate(legacy).returncode, 0)

    def test_reuse_gates_every_heavy_job_and_records_proofs_only_from_real_validation(self):
        """Heavy jobs honor a verified reuse, and a proof is written only after real PR validation."""
        for name in ('offline-zsp', 'compile-tests', 'static-analysis', 'tests', 'coverage', 'secondary-variant'):
            header = self.job_block(self.workflow, name).split('    steps:', 1)[0]
            self.assertIn("needs.changes.outputs.reuse == 'none'", header, name)
        # Pushes are the only lint cache writers, so a reused push that changed lint inputs still lints.
        lint = self.job_block(self.workflow, 'static-analysis').split('    steps:', 1)[0]
        self.assertIn("(needs.changes.outputs.reuse == 'none' || (needs.changes.outputs.reuse == 'push' && "
                      "needs.changes.outputs.lint_writer == 'true'))", lint)
        # A reused push keeps the job that refreshes Gradle caches and stages the Maestro APK, the
        # one that assembles the manual testing guide, and the Compose reports master pushes own.
        for name in ('tooling-contracts', 'build-contracts', 'compose-compiler'):
            header = self.job_block(self.workflow, name).split('    steps:', 1)[0]
            self.assertIn("needs.changes.outputs.reuse != 'tree'", header, name)
            self.assertNotIn("reuse == 'none'", header, name)
        for output in ('reuse', 'reuse_run', 'tree', 'lint_writer'):
            self.assertIn(f'      {output}: ${{{{ steps.reuse.outputs.{output} }}}}\n', self.changes)
        self.assertIn('      pr_base: ${{ steps.classify.outputs.pr_base }}\n', self.changes)
        self.assertIn('      proof_base: ${{ steps.classify.outputs.proof_base }}\n', self.changes)
        self.assertIn('      actions: read\n', self.changes)
        self.assertNotIn('actions: write', self.changes)
        lookup = self.named_step(self.changes, 'Look for a verified result on identical content')
        self.assertIn('vars.ANDROID_CI_REUSE', lookup)
        self.assertIn('scripts/ci_reuse.py', lookup)
        self.assertIn('--before "$CI_BEFORE_SHA"', lookup)
        self.assertIn('CI_BEFORE_SHA: ${{ github.event.before }}', lookup)
        self.assertIn('CI_BASE_SHA: ${{ steps.classify.outputs.proof_base }}', lookup)
        self.assertIn("printf 'reuse=none\\nreuse_run=\\ntree=\\nlint_writer=false\\n' >> \"$GITHUB_OUTPUT\"", lookup)
        for name in ('Write the validated tree proof', 'Retain the validated tree proof'):
            step = self.named_step(self.gate, name)
            for condition in ('success()', "github.event_name == 'pull_request'",
                              "github.base_ref == 'master'", "needs.changes.outputs.proof_base != ''",
                              "needs.changes.outputs.reuse == 'none'", "needs.changes.outputs.docs_only == 'false'"):
                self.assertIn(condition, step, (name, condition))
            # A proof is an optimisation, so an artifact-service error must not fail the required check.
            self.assertIn('continue-on-error: true', step, name)
        proof = self.named_step(self.gate, 'Retain the validated tree proof')
        self.assertIn('name: android-ci-attest-master-${{ needs.changes.outputs.proof_base }}-'
                      '${{ needs.changes.outputs.ci_mode }}-${{ needs.changes.outputs.tree }}', proof)
        self.assertIn('retention-days: 7', proof)
        self.assertIn('id: proof_upload', proof)
        self.assertIn('name: Record validated tree proof ${{ steps.proof_upload.outputs.artifact-id }}', self.gate)
        self.assertIn("steps.proof_upload.outcome == 'success'", self.gate)

    def test_pr_tooling_uses_the_verified_checkout_base(self):
        """Guide and source-size checks use the same verified base as PR classification."""
        manual = self.named_step(self.tooling_contracts, 'Validate manual release guide')
        assemble = self.named_step(self.tooling_contracts, 'Assemble the source-bound manual testing guide')
        size = self.named_step(self.tooling_contracts, 'Check the source file size baseline only shrinks')
        self.assertIn('PR_BASE_SHA: ${{ needs.changes.outputs.pr_base }}', manual)
        self.assertIn('${PR_BASE_SHA:?', manual)
        self.assertEqual(self.tooling_contracts.count('python3 scripts/check_manual_test_guide.py'), 1)
        self.assertIn('--output-dir build/manual-release-testing', manual)
        self.assertNotIn('check_manual_test_guide.py', assemble)
        self.assertIn('BASE_SHA: ${{ needs.changes.outputs.pr_base || github.event.merge_group.base_sha }}', size)

    def test_classifier_and_lookup_run_first_and_isolated_before_other_pr_code(self):
        """Nothing PR-controlled runs before the steps that decide the lane, the tree and the reuse."""
        steps = re.findall(r'^      - name: (.+)$', self.changes, re.MULTILINE)
        classify = 'Classify complete PR diff'
        lookup = 'Look for a verified result on identical content'
        self.assertEqual(steps, ['Checkout', 'Clean workspace before checkout retry', 'Checkout (retry)',
                                 'Read current full-CI override', classify, lookup,
                                 'Require Stable MarmotKit on master',
                                 'Verify Stable promotions on develop',
                                 'Test conservative CI classification'])
        for name, command in ((classify, 'python3 -I scripts/check_ci_changes.py'),
                              (lookup, 'python3 -I scripts/ci_reuse.py')):
            step = self.named_step(self.changes, name)
            self.assertIn(command, step)
            self.assertIn("GIT_NO_REPLACE_OBJECTS: '1'", step)

    def test_merge_group_fail_fast_watches_without_joining_the_aggregate(self):
        """The watcher cancels a failed or dropped queue run, runs no repository code and never gates."""
        watcher = self.job_block(self.workflow, 'merge-group-fail-fast')
        self.assertIn("    if: github.event_name == 'merge_group'\n", watcher)
        self.assertIn('    continue-on-error: true\n', watcher)
        self.assertIn('      actions: write\n      checks: read\n      contents: read\n', watcher)
        for forbidden in ('actions/checkout', './gradlew', 'secrets', 'checks: write', 'contents: write'):
            self.assertNotIn(forbidden, watcher)
        required = re.search(r'REQUIRED_JOB: (.+)', watcher).group(1)
        self.assertIn(f'    name: {required}${{{{', self.gate)

    def run_watcher(self, polls, head_ref='', ref_sha=''):
        """Run the watcher's real shell against a fake `gh`, returning (exit code, recorded calls)."""
        step = self.named_step(self.job_block(self.workflow, 'merge-group-fail-fast'),
                               'Cancel the run when a job fails')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for number, rows in enumerate(polls, 1):
                (root / f'jobs.{number}').write_text(''.join('\t'.join(row) + '\n' for row in rows))
            (root / 'jobs.last').write_text((root / f'jobs.{len(polls)}').read_text())
            fake = root / 'bin'
            fake.mkdir()
            (fake / 'gh').write_text(textwrap.dedent('''\
                #!/bin/bash
                echo "$*" >> "$FAKE_LOG"
                case "$*" in
                  *"/jobs?per_page=100"*)
                    n=$(cat "$FAKE_DIR/count" 2>/dev/null || echo 0); n=$((n + 1)); echo "$n" > "$FAKE_DIR/count"
                    f="$FAKE_DIR/jobs.$n"; [[ -f "$f" ]] || f="$FAKE_DIR/jobs.last"; cat "$f" ;;
                  *"/annotations"*) echo "annotation" ;;
                  *"git/matching-refs"*) printf '%s\\n' "$FAKE_REF_SHA" ;;
                esac
                '''))
            (fake / 'sleep').write_text('#!/bin/bash\nexit 0\n')
            for tool in fake.iterdir():
                tool.chmod(0o755)
            log = root / 'log'
            log.write_text('')
            result = subprocess.run(['bash', '-c', script], capture_output=True, text=True, timeout=60, env={
                **os.environ, 'PATH': f'{fake}:{os.environ["PATH"]}', 'FAKE_DIR': str(root), 'FAKE_LOG': str(log),
                'FAKE_REF_SHA': ref_sha, 'GH_TOKEN': 'x',
                'GH_REPO': 'o/r', 'RUN_ID': '9', 'HEAD_REF': head_ref, 'HEAD_SHA': 'b' * 40,
                'REQUIRED_JOB': 'Compile, test, ktlint, detekt, Android lint'})
            return result.returncode, log.read_text()

    def test_fail_fast_cancels_on_the_first_failed_job_and_otherwise_waits(self):
        """A failed job cancels the run at once, while skips and the aggregate's start never do."""
        url = 'https://api.github.com/check-runs/1'
        healthy = [('Android lint (Zapstore)', 'in_progress', '', url), ('changes', 'completed', 'skipped', url)]
        aggregate = healthy + [('Compile, test, ktlint, detekt, Android lint', 'queued', '', url)]
        code, calls = self.run_watcher([healthy, healthy, aggregate])
        self.assertEqual(code, 0)
        self.assertNotIn('run cancel', calls)
        failed = [('Unit tests (Zapstore, shard 0)', 'completed', 'failure', url)] + healthy
        code, calls = self.run_watcher([failed])
        self.assertEqual(code, 0)
        self.assertIn('run cancel 9', calls)
        self.assertIn('/annotations', calls)
        code, calls = self.run_watcher([[('Unit tests (Zapstore, shard 0)', 'completed', 'cancelled', url)]])
        self.assertIn('run cancel 9', calls)

    def test_fail_fast_cancels_a_dropped_group_only_after_two_consecutive_misses(self):
        """A group the queue dropped is cancelled after two clean lookups, never on one or a failure."""
        ref = 'refs/heads/gh-readonly-queue/master/pr-1-abc'
        url = 'https://api.github.com/check-runs/1'
        healthy = [('Android lint (Zapstore)', 'in_progress', '', url)]
        aggregate = healthy + [('Compile, test, ktlint, detekt, Android lint', 'queued', '', url)]
        code, calls = self.run_watcher([healthy] * 4, head_ref=ref, ref_sha='c' * 40)
        self.assertEqual(code, 0)
        self.assertIn('run cancel 9', calls)
        self.assertEqual(calls.count('/jobs?per_page=100'), 2)
        # One miss is not enough: the aggregate starting on the next poll ends the watch.
        code, calls = self.run_watcher([healthy, aggregate], head_ref=ref, ref_sha='c' * 40)
        self.assertEqual(code, 0)
        self.assertNotIn('run cancel', calls)
        # The group's branch still points at this commit, so the run keeps going until the aggregate starts.
        code, calls = self.run_watcher([healthy, healthy, healthy, aggregate], head_ref=ref, ref_sha='b' * 40)
        self.assertEqual(code, 0)
        self.assertNotIn('run cancel', calls)

    def test_job_caches(self):
        """Every workload restores its own task cache; only shared branches write.

        Branch-scoped PR entries cannot be shared yet still count toward the
        repository quota, where they evicted the shared entries every PR restores.
        """
        gradle_setup_steps = re.findall(
            r'(?ms)^      - name: Set up Gradle\n.*?(?=^      - |^  [a-z]|\Z)',
            self.workflow,
        )
        self.assertEqual(len(gradle_setup_steps), 7)
        shared = "github.ref != 'refs/heads/develop' && github.ref != 'refs/heads/master'"
        for job_name, job in (
            ('coverage', self.coverage),
            ('compose-compiler', self.compose_compiler),
            ('secondary-variant', self.secondary),
        ):
            with self.subTest(job=job_name):
                # Report, post-merge --no-build-cache, and PR-only jobs stay read-only.
                step = self.named_step(job, 'Set up Gradle')
                self.assertIn('cache-read-only: true\n', step)

        # Both compile flavors write their per-flavor build cache (including Play and
        # androidTest, which Zapstore shard 0 never compiles) on non-schedule develop/master
        # runs; scheduled runs, PRs, and merge groups stay read-only, and cache-cleanup
        # prunes unused entries before saving.
        compile_step = self.named_step(self.compile_tests, 'Set up Gradle')
        self.assertIn(
            "cache-read-only: ${{ github.event_name == 'schedule' || (" + shared + ') }}\n',
            compile_step,
        )
        self.assertIn('cache-cleanup: always\n', compile_step)

        # Single unit-shard writer (Zapstore shard 0, non-schedule develop/master) avoids duplicate writes and ReserveCacheError.
        tests_step = self.named_step(self.tests_job, 'Set up Gradle')
        self.assertIn(
            "cache-read-only: ${{ matrix.flavor != 'Zapstore' || matrix.shard != 0 || github.event_name == 'schedule' || ("
            + shared
            + ') }}\n',
            tests_step,
        )

        # Single phase writer (tooling, non-schedule develop/master) prevents tooling+contracts+baseline ReserveCacheError races.
        contracts_step = self.named_step(self.build_contracts, 'Set up Gradle')
        self.assertIn(
            "cache-read-only: ${{ matrix.phase != 'tooling' || github.event_name == 'schedule' || ("
            + shared
            + ') }}\n',
            contracts_step,
        )
        # Intentional negative Gradle fixtures now run in read-only contracts; keep always-on cache cleanup.
        self.assertIn('cache-cleanup: always\n', contracts_step)

        # Both lint flavors write their per-flavor matrix cache on non-schedule develop/master runs; schedule stays read-only.
        lint_step = self.named_step(self.static_analysis, 'Set up Gradle')
        self.assertIn(
            "cache-read-only: ${{ github.event_name == 'schedule' || (" + shared + ') }}\n',
            lint_step,
        )
        self.assertNotIn('uses: actions/cache@', self.workflow)
        self.assertEqual(self.workflow.count('uses: actions/cache/restore@'), 10)
        self.assertEqual(self.workflow.count('uses: actions/cache/save@'), 4)
        save_step = self.named_step(self.tests_job, 'Save MarmotKit artifact')
        # Zapstore is the only flavor every event runs.
        self.assertIn("matrix.flavor == 'Zapstore' && matrix.shard == 0", save_step)
        self.assertIn("(github.ref == 'refs/heads/develop' || github.ref == 'refs/heads/master')", save_step)
        self.assertIn("steps.marmotkit-cache.outputs.cache-hit != 'true'", save_step)
        ffmpeg_restore = self.named_step(self.tooling_contracts, 'Restore pinned FFmpeg archive')
        ffmpeg_save = self.named_step(self.tooling_contracts, 'Save pinned FFmpeg archive')
        self.assertIn("(github.ref == 'refs/heads/develop' || github.ref == 'refs/heads/master') &&", ffmpeg_save)
        self.assertIn("steps.ffmpeg-replay-cache.outputs.cache-hit != 'true'", ffmpeg_save)
        for step in (ffmpeg_restore, ffmpeg_save):
            self.assertIn("steps.video-replay.outputs.ffmpeg-sha != ''", step)
            self.assertIn('path: ${{ runner.temp }}/video-replay-archive', step)
            self.assertIn('key: video-replay-ffmpeg-${{ steps.video-replay.outputs.ffmpeg-sha }}', step)
            self.assertNotIn('restore-keys:', step)

    def test_media_decoder_cache_uses_verified_single_writer_outputs(self):
        """Media decoder cache restores only manifest + jniLibs with exact keys and a single shared-branch writer."""
        compute = self.named_step(self.build_contracts, 'Compute media decoder cache key')
        restore = self.named_step(self.build_contracts, 'Restore media decoder cache')
        save = self.named_step(self.build_contracts, 'Save media decoder cache')
        check_x86 = self.named_step(self.build_contracts, 'Check x86_64 media decoder cache')
        prep_x86 = self.named_step(self.build_contracts, 'Prepare x86_64 media decoder cache for shipping phases')
        save_x86 = self.named_step(self.build_contracts, 'Save x86_64 media decoder cache')
        self.assertIn("if: matrix.phase == 'baseline' || endsWith(matrix.phase, 'ZapstoreRelease')", compute)
        self.assertIn('python3 scripts/prepare_media_decoder.py --cache-key', compute)
        self.assertIn('^[0-9a-f]{64}$', compute)
        # Execute the real key-computation step for each phase so shipping and baseline keys cannot drift.
        compute_script = self.run_block(compute).replace('python3 ', f'{shlex.quote(sys.executable)} ')
        expected_all = media_decoder_cache_key(list(ABIS))
        expected_x86_64 = media_decoder_cache_key(['x86_64'])
        self.assertNotEqual(expected_all, expected_x86_64)
        for phase, expected_outputs in (
            ('baseline', {'key': expected_all, 'x86_64_key': expected_x86_64}),
            ('stagingZapstoreRelease', {'key': expected_x86_64}),
            ('productionZapstoreRelease', {'key': expected_x86_64}),
        ):
            with self.subTest(phase=phase), tempfile.TemporaryDirectory() as directory:
                github_output = Path(directory) / 'github_output.txt'
                github_output.write_text('')
                result = subprocess.run(
                    ['bash', '-c', compute_script],
                    cwd=ROOT,
                    env={**os.environ, 'BUILD_PHASE': phase, 'GITHUB_OUTPUT': str(github_output)},
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                parsed = dict(
                    line.split('=', 1) for line in github_output.read_text().splitlines() if line
                )
                self.assertEqual(parsed, expected_outputs)
        self.assertIn("if: matrix.phase == 'baseline' || endsWith(matrix.phase, 'ZapstoreRelease')", restore)
        self.assertIn('lookup-only: true', check_x86)
        self.assertIn(':app:prepareNativeMediaDecoder', prep_x86)
        self.assertIn('-Pandroid.injected.build.abi=x86_64', prep_x86)
        self.assertIn('--no-daemon', prep_x86)
        for step, key_expr in (
            (restore, '${{ steps.media_decoder.outputs.key }}'),
            (save, '${{ steps.media_decoder.outputs.key }}'),
            (check_x86, '${{ steps.media_decoder.outputs.x86_64_key }}'),
            (save_x86, '${{ steps.media_decoder.outputs.x86_64_key }}'),
        ):
            self.assertIn(f'~/.gradle/caches/whitenoise/media-decoder/{key_expr}/manifest.json', step)
            self.assertIn(f'~/.gradle/caches/whitenoise/media-decoder/{key_expr}/jniLibs', step)
            self.assertIn(f'key: media-decoder-${{{{ runner.os }}}}-{key_expr}', step)
            self.assertNotIn('restore-keys:', step)
            self.assertNotIn('/downloads', step)
            self.assertNotIn('/tools', step)
        for step, hit_expr in (
            (save, "steps.media_decoder_cache.outputs.cache-hit != 'true'"),
            (prep_x86, "steps.media_decoder_x86_64_cache.outputs.cache-hit != 'true'"),
            (save_x86, "steps.media_decoder_x86_64_cache.outputs.cache-hit != 'true'"),
        ):
            self.assertIn("matrix.phase == 'baseline'", step)
            self.assertIn("github.event_name != 'schedule'", step)
            self.assertIn("(github.ref == 'refs/heads/develop' || github.ref == 'refs/heads/master')", step)
            self.assertIn(hit_expr, step)

    def test_gradle_cache_writers_outside_ci(self):
        """Shared branches keep one Gradle home entry per lane that PR runs restore.

        Each writer adds a few hundred MB per shared-branch push. Matrix duplicates and
        read-only jobs read whichever entry is newest instead, and no workflow may use
        combined actions/cache@ writes that create duplicate PR-scoped entries and evict
        the shared Gradle caches. Jobs that decode a signing keystore restore nothing,
        because preview builds run PR code on the repository's cache scope.
        """
        shared = "github.ref != 'refs/heads/develop' && github.ref != 'refs/heads/master'"
        expected = {
            'android-instrumented.yml': [
                'true',  # The opt-in physical attachment APK build is read-only.
                "${{ matrix.distribution != 'Zapstore' || (" + shared + ') }}',
                '${{ matrix.shard != 0 || (' + shared + ') }}',
                '${{ ' + shared + ' }}',
                'true',
            ],
            'android-production-release.yml': ['disabled'],
            'android-release-runtime.yml': ['true', 'true'],
            'android-staging-apk.yml': ['disabled', 'true', 'true'],
            'codeql.yml': ['true'],
            'dependency-submission.yml': ['true'],
            'fuzz-scheduled.yml': ['true'],
        }
        for filename, values in expected.items():
            with self.subTest(filename=filename):
                workflow = WORKFLOW.with_name(filename).read_text()
                steps = re.findall(
                    r'(?ms)uses: gradle/actions/(?:setup-gradle|dependency-submission)@.*?(?=^      - |^  [a-z]|\Z)',
                    workflow,
                )
                found = [
                    'disabled'
                    if 'cache-disabled: true\n' in step
                    else match.group(1) if (match := re.search(r'cache-read-only: (.+)\n', step)) else None
                    for step in steps
                ]
                self.assertEqual(found, values)
        for workflow_path in sorted(WORKFLOW.parent.glob('*.yml')):
            with self.subTest(workflow=workflow_path.name):
                self.assertNotIn('uses: actions/cache@', workflow_path.read_text())

    def test_build_phases(self):
        """Style/tooling, Gradle contract/probe fixtures, and packaging run in parallel phases."""
        matrix = self.build_contracts.split('    steps:', 1)[0]
        self.assertIn(
            """phase: ${{ fromJSON(needs.changes.outputs.ci_mode == 'compile-pr' && '["source-style"]' ||""", matrix)
        self.assertIn(
            """((github.event.pull_request.draft && needs.changes.outputs.full_matrix != 'true') || needs.changes.outputs.precheck == 'true') && '["tooling", "contracts"]'""",
            matrix,
        )
        self.assertIn(
            """(github.event_name == 'merge_group' || (github.event_name == 'pull_request' && needs.changes.outputs.full_matrix == 'true')) && '["tooling", "contracts", "baseline", "productionZapstoreRelease", "stagingZapstoreRelease"]' || '["tooling", "contracts", "baseline"]'""",
            matrix,
        )
        self.assertIn('fail-fast: false', self.build_contracts)
        for name, phase in (
            ('Compile (Kotlin)', 'tooling'),
            ('Prepare MarmotKit API signature', 'contracts'),
            ('Upload MarmotKit API signature', 'contracts'),
            ('Verify packaged system labels for every app variant', 'contracts'),
            ('Verify production signing and bundle task isolation', 'contracts'),
            ('Type-resolved detekt probes', 'contracts'),
            ('Verify dependency security resolution fixture', 'contracts'),
            ('Assemble app for Baseline Profile verification', 'baseline'),
            ('Verify packaged Baseline Profile assets', 'baseline'),
        ):
            step = self.named_step(self.build_contracts, name)
            self.assertIn(f"if: matrix.phase == '{phase}'", step)
        self.assertIn('android-ci-reports-build-contracts-${{ matrix.phase }}', self.build_contracts)
        self.assertIn('android-ci-gradle-profiles-build-contracts-${{ matrix.phase }}', self.build_contracts)

    def test_shipping_apks_must_carry_a_matching_install_time_profile(self):
        """The R8 APKs, not only the unminified benchmark APK, are checked in CI and by the release script."""
        step = self.named_step(self.build_contracts, 'Verify the shipping APK Baseline Profile')
        self.assertIn("        if: endsWith(matrix.phase, 'ZapstoreRelease')\n", step)
        self.assertIn('PROFILE_APK_PATH: ${{ steps.shipping_apk.outputs.path }}', step)
        self.assertIn('bash scripts/verify-baseline-profile.sh "$PROFILE_APK_PATH" "$merged"', step)
        self.assertNotIn('continue-on-error', step)
        release = (WORKFLOW.parents[2] / 'scripts/release.sh').read_text()
        self.assertIn('  bash "$REPO_DIR/scripts/verify-baseline-profile.sh" "$apk"\n}\n', release)

    def test_shipping_phases_fail_the_required_check_on_a_dex_budget_violation(self):
        """Each shipping phase budgets its own unsigned R8 build, and nothing turns a failure into a pass."""
        steps = ('Assemble shipping R8 APK for the DEX method budget', 'Locate shipping R8 APK',
                 'Enforce shipping post-R8 DEX method budget')
        for name in steps:
            with self.subTest(step=name):
                step = self.named_step(self.build_contracts, name)
                self.assertIn("        if: endsWith(matrix.phase, 'ZapstoreRelease')\n", step)
                self.assertNotIn('continue-on-error', step)
                self.assertNotIn('|| true', step)
        # Each step must measure its own phase, so the staging leg can never budget a production build.
        for name in steps[:2]:
            self.assertIn('          SHIPPING_VARIANT: ${{ matrix.phase }}\n',
                          self.named_step(self.build_contracts, name))
        build = self.named_step(self.build_contracts, steps[0])
        self.assertIn("WHITENOISE_ALLOW_UNSIGNED_RELEASE: 'true'", build)
        self.assertNotIn('KEYSTORE', build)
        self.assertNotIn('allowUnconfiguredProductionFirebase', build)
        self.assertIn('./gradlew ":app:assemble$task" -x ":app:lintVital$task"', build)
        # The audit flag keeps or drops staging code, so the budget measures the value staging ships with.
        staging_apk = WORKFLOW.with_name('android-staging-apk.yml').read_text()
        for name, value in (('WHITENOISE_AUDIT_RUNTIME_REQUIRED', "'true'"),
                            ('WHITENOISE_AUDIT_DATA_MODE', 'obfuscated_sensitive_data')):
            with self.subTest(flag=name):
                self.assertIn(f'          {name}: {value}\n', build)
                self.assertIn(f"printf '{name}={value.strip(chr(39))}\\n'", staging_apk)
        budget = self.named_step(self.build_contracts, steps[2])
        self.assertIn('        run: >-\n          python3 scripts/dex_method_budget.py\n', budget)
        self.assertIn('          DEX_BUDGET_VARIANT: ${{ matrix.phase }}\n', budget)
        self.assertIn('--apk "$DEX_BUDGET_APK_PATH"', budget)
        self.assertIn('DEX_BUDGET_APK_PATH: ${{ steps.shipping_apk.outputs.path }}', budget)
        self.assertIn('--mapping "app/build/outputs/mapping/$DEX_BUDGET_VARIANT/mapping.txt"', budget)
        self.assertIn('--variant "$DEX_BUDGET_VARIANT"', budget)
        self.assertIn('${{ github.sha }}', budget)
        positions = [self.build_contracts.index(f'      - name: {name}\n') for name in steps]
        self.assertEqual(sorted(positions), positions)
        report = self.named_step(self.build_contracts, 'Upload shipping DEX method report')
        self.assertIn("if: ${{ always() && endsWith(matrix.phase, 'ZapstoreRelease') }}", report)
        # A retried shipping phase must replace its earlier attempt's artifacts rather than fail on the name.
        timings = self.named_step(self.build_contracts, 'Upload Gradle timing reports')
        for upload in (report, timings):
            self.assertIn('          overwrite: true\n', upload)
        self.assertIn('build-contracts', self.dependencies)

    def test_dependency_qualification_follows_a_restored_committed_trust_root(self):
        """After a capture, qualification runs only once the trust-root check has restored and proved committed bytes."""
        job = self.build_contracts
        retain = job.index('      - name: Retain dependency-control bootstrap candidates\n')
        require = job.index('      - name: Require the committed dependency trust root for qualification\n')
        qualify = job.index('      - name: Qualify dependency submission graph generation\n')
        self.assertLess(retain, require)
        self.assertLess(require, qualify)
        step = self.named_step(job, 'Require the committed dependency trust root for qualification')
        self.assertIn("if: matrix.phase == 'tooling'", step)
        self.assertIn("RESTORE_CAPTURE: ${{ github.event_name == 'workflow_dispatch' && "
                      "(inputs.capture_dependency_inputs || inputs.capture_benchmark_dependency_inputs) }}", step)
        self.assertIn('./scripts/require-committed-dependency-trust-root.sh', step)

    def test_trust_root_check_restores_capture_rewrites_and_rejects_them_otherwise(self):
        """A capture's rewritten or new locks are restored in capture mode and rejected in every other mode."""
        script = WORKFLOW.parents[2] / 'scripts/require-committed-dependency-trust-root.sh'
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            # The throwaway repository ignores the machine's git configuration, such as commit signing.
            isolated = {**os.environ, 'GIT_CONFIG_GLOBAL': os.devnull, 'GIT_CONFIG_NOSYSTEM': '1'}

            def git(*arguments):
                """Run git in the throwaway repository and return its output."""
                return subprocess.run(['git', *arguments], cwd=root, check=True, capture_output=True,
                                      text=True, env=isolated).stdout

            def check(restore):
                """Run the trust-root check with or without capture restoration."""
                return subprocess.run(['bash', str(script)], cwd=root, capture_output=True, text=True, check=False,
                                      env={**isolated, 'RESTORE_CAPTURE': restore})

            git('init', '-q')
            git('config', 'user.email', 'ci@example.invalid')
            git('config', 'user.name', 'CI')
            (root / 'gradle').mkdir()
            (root / 'app').mkdir()
            committed = {'gradle/verification-metadata.xml': '<committed/>\n', 'gradle.lockfile': 'empty=\n',
                         'app/gradle.lockfile': 'example:library:1.0=releaseRuntimeClasspath\nempty=\n'}
            for relative, text in committed.items():
                (root / relative).write_text(text)
            git('add', '.')
            git('commit', '-q', '-m', 'trust root')
            self.assertEqual(0, check('false').returncode)

            def capture():
                """Rewrite the trust root the way a capture run does, including a new lockfile."""
                (root / 'gradle/verification-metadata.xml').write_text('<captured/>\n')
                (root / 'app/gradle.lockfile').write_text('example:library:2.0=releaseRuntimeClasspath\nempty=\n')
                (root / 'app/buildscript-gradle.lockfile').write_text('empty=classpath\n')

            capture()
            self.assertNotEqual(0, check('false').returncode)
            (root / 'gradle/verification-metadata.xml').write_text('<committed/>\n')
            (root / 'app/gradle.lockfile').write_text(committed['app/gradle.lockfile'])
            rejected = check('false')
            self.assertNotEqual(0, rejected.returncode)
            self.assertIn('uncommitted lockfiles', rejected.stderr)
            capture()
            restored = check('true')
            self.assertEqual(0, restored.returncode, restored.stderr)
            for relative, text in committed.items():
                self.assertEqual(text, (root / relative).read_text())
            self.assertFalse((root / 'app/buildscript-gradle.lockfile').exists())
            self.assertEqual('', git('status', '--porcelain'))

    def test_lightweight_tooling_and_test_builds_reuse_the_gradle_daemon(self):
        """Measured lightweight steps reuse a JVM; heavier tooling stays isolated."""
        # Each shard runs one supervised Gradle invocation; coverage runs one more.
        invocations = self.gradle_steps(self.tests_job)
        self.assertEqual(len(invocations), 1)
        self.assertIn('--no-daemon', self.named_step(self.tests_job, 'Unit tests'))
        self.assertEqual(len(self.gradle_steps(self.coverage)), 1)
        self.assertIn('--no-daemon', self.named_step(self.coverage, 'Coverage gate and report (Kover)'))
        invocations = []
        tooling = [step for step in self.gradle_steps(self.build_contracts)
                   if "if: matrix.phase == 'tooling'" in step and
                   '- name: Capture dependency-control bootstrap candidates' not in step]
        self.assertEqual(len(tooling), 2)
        contracts = [step for step in self.gradle_steps(self.build_contracts)
                     if "if: matrix.phase == 'contracts'" in step]
        self.assertEqual(len(contracts), 2)
        capture = self.named_step(self.build_contracts, 'Capture dependency-control bootstrap candidates')
        self.assertIn("if: always() && matrix.phase == 'tooling' && github.event_name == 'workflow_dispatch' "
                      "&& (inputs.capture_dependency_inputs || inputs.capture_benchmark_dependency_inputs)", capture)
        self.assertNotIn('assemble', capture)
        retained = self.named_step(self.build_contracts, 'Retain dependency-control bootstrap candidates')
        self.assertIn("github.event_name == 'workflow_dispatch' && "
                      "(inputs.capture_dependency_inputs || inputs.capture_benchmark_dependency_inputs)", retained)
        self.assertIn('--write-locks --write-verification-metadata sha256', capture)
        self.assertIn('--no-daemon', capture)
        label_step = self.named_step(self.build_contracts,
                                     'Verify packaged system labels for every app variant')
        self.assertIn('./scripts/test-system-labels.sh', label_step)
        self.assertIn('./gradlew --stop', label_step)
        self.assertLess(label_step.index('./scripts/test-system-labels.sh'),
                        label_step.index('./gradlew --stop'))
        self.assertLess(self.build_contracts.index(label_step),
                        self.build_contracts.index('      - name: Compile (Kotlin)'))
        self.assertLess(self.build_contracts.index(label_step),
                        self.build_contracts.index('      - name: Verify production signing and bundle task isolation'))
        api = self.named_step(self.build_contracts, 'Prepare MarmotKit API signature')
        self.assertTrue(all(' --daemon ' in step for step in invocations + [api]))
        self.assertTrue(all(' --no-daemon ' not in step for step in invocations + [api]))

        for name in ('Compile (Kotlin)', 'ktlint and detekt',
                     'Assemble app for Baseline Profile verification',
                     'Assemble shipping R8 APK for the DEX method budget'):
            isolated = self.named_step(self.build_contracts, name)
            self.assertIn(' --no-daemon ', isolated)
            self.assertNotIn(' --daemon ', isolated)
        labels = (WORKFLOW.parents[2] / 'scripts/test-system-labels.sh').read_text()
        self.assertIn('common_args=(--daemon --stacktrace)', labels)
        self.assertIn('PR_PREVIEW_CHANNEL=stable', labels)
        self.assertIn('PR_PREVIEW_CHANNEL=isolated', labels)

    def test_all_successful_jobs_pass(self):
        """A complete green matrix permits the existing required check to pass."""
        result = self.run_gate(self.successful_outcomes())
        self.assertEqual(result.returncode, 0, result.stderr)
        for job in self.dependencies:
            self.assertIn(f"{job}: {self.successful_outcomes()[job]['result']}", result.stdout)

    def test_release_lint_remains_required(self):
        """Hoisting lint out of APK builds must preserve both release checks."""
        workflow = WORKFLOW.with_name('android-repro-verify.yml').read_text()
        self.assertIn('variant: [Production, Staging]', workflow)
        self.assertIn(':app:lintVital${{ matrix.variant }}ZapstoreRelease', workflow)
        gate = self.job_block(workflow, 'verify')
        self.assertIn('needs: [changes, build, lint]', gate)
        self.assertIn('if: always()', gate)
        step = self.named_step(gate, 'Require independent builds and release lint')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        for campaign in ('true', 'false', '', 'unexpected'):
            for event in ('pull_request', 'merge_group', 'schedule', 'workflow_dispatch', 'push'):
                for changes in ('success', 'failure', 'skipped', 'cancelled'):
                    for build in ('success', 'failure', 'cancelled', 'skipped'):
                        for lint in ('success', 'failure', 'cancelled', 'skipped'):
                            result = subprocess.run(['bash', '-c', script], env={**os.environ,
                                'CHANGES_RESULT': changes, 'CAMPAIGNS': campaign,
                                'CI_EVENT': event, 'BUILD_RESULT': build, 'LINT_RESULT': lint},
                                capture_output=True, check=False)
                            expected = changes == lint == 'success' and (
                                campaign == 'true' and build == 'success' or
                                campaign == 'false' and event in {'pull_request', 'merge_group'} and build == 'skipped')
                            self.assertEqual(result.returncode == 0, expected,
                                             (campaign, event, changes, build, lint))

    def test_release_workflows_defer_only_whole_draft_runs(self):
        """Drafts skip every release lane; a partial skip or non-draft skip stays red."""
        repro = WORKFLOW.with_name('android-repro-verify.yml').read_text()
        step = self.named_step(self.job_block(repro, 'verify'), 'Require independent builds and release lint')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        for draft in ('true', 'false', ''):
            for changes in ('success', 'skipped'):
                for build in ('success', 'skipped'):
                    for lint in ('success', 'skipped'):
                        result = subprocess.run(['bash', '-c', script], env={**os.environ,
                            'CHANGES_RESULT': changes, 'CAMPAIGNS': '' if changes == 'skipped' else 'true',
                            'CI_EVENT': 'pull_request', 'BUILD_RESULT': build, 'LINT_RESULT': lint,
                            'DRAFT_PR': draft}, capture_output=True, check=False)
                        expected = (changes == build == lint == 'skipped' and draft == 'true' or
                                    changes == build == lint == 'success')
                        self.assertEqual(result.returncode == 0, expected, (draft, changes, build, lint))
        runtime = WORKFLOW.with_name('android-release-runtime.yml').read_text()
        step = self.named_step(self.job_block(runtime, 'verify'), 'Require both runtime-verifier lanes')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        for draft in ('true', 'false', ''):
            for production in ('success', 'skipped', 'failure'):
                for staging in ('success', 'skipped', 'failure'):
                    result = subprocess.run(['bash', '-c', script], env={**os.environ,
                        'PRODUCTION_RESULT': production, 'STAGING_ANDROID17_RESULT': staging,
                        'DRAFT_PR': draft}, capture_output=True, check=False)
                    expected = (production == staging == 'success' or
                                production == staging == 'skipped' and draft == 'true')
                    self.assertEqual(result.returncode == 0, expected, (draft, production, staging))
        for workflow in (repro, runtime):
            events = workflow.split('\non:\n', 1)[1].split('\nconcurrency:', 1)[0]
            self.assertIn("  push:\n    branches: [master]\n    tags:\n      - '*'\n", events)
            self.assertIn('  schedule:\n', events)
            self.assertIn('  merge_group:\n    types: [checks_requested]\n', events)
            self.assertIn('    paths:\n', events)
            self.assertIn("      - 'app/build.gradle.kts'\n", events)
            self.assertIn("      - 'gradle/**'\n", events)

    def test_release_path_filters_cover_every_root_script_build_input(self):
        """A diff touching only a Gradle-declared script input still starts release checks."""
        scripts = set(re.findall(r'inputs\.file\(rootProject\.file\("(scripts/[^"]+)"\)\)', self.app_build))
        self.assertIn('scripts/prepare_marmotkit_artifact.py', scripts)
        # Compose stability configuration changes the release bytecode.
        scripts |= set(re.findall(r'stabilityConfigurationFiles\.add\([^)]*file\("([^"]+)"\)', self.app_build))
        self.assertIn('config/compose-stability.conf', scripts)
        for name in ('android-release-runtime.yml', 'android-repro-verify.yml'):
            triggers = pr_paths(WORKFLOW.with_name(name).read_text())
            for script in sorted(scripts):
                with self.subTest(workflow=name, script=script):
                    self.assertTrue(matches(script, triggers))

    def test_native_decoder_build_inputs_start_release_checks_without_selecting_ui(self):
        """Native-only and builder-only diffs start both optimized validation campaigns."""
        root = APP_BUILD.parent.parent
        native = root / 'native/media-decoder'
        inputs = ['scripts/prepare_media_decoder.py'] + [
            path.relative_to(root).as_posix() for path in sorted(native.rglob('*')) if path.is_file()]
        for required in ('native/media-decoder/media_decoder.cpp', 'native/media-decoder/lock.json'):
            self.assertIn(required, inputs)
        self.assertGreater(len(inputs), 4)
        ordinary = ('app/src/main/java/example/Screen.kt', 'app/src/main/res/values/strings.xml')
        for name in ('android-release-runtime.yml', 'android-repro-verify.yml'):
            triggers = pr_paths(WORKFLOW.with_name(name).read_text())
            for path in inputs:
                with self.subTest(workflow=name, native_input=path):
                    self.assertTrue(matches(path, triggers))
            for path in ordinary:
                with self.subTest(workflow=name, ordinary_ui=path):
                    self.assertFalse(matches(path, triggers))

    def test_any_non_successful_job_blocks(self):
        """Failure, cancellation, and skipped matrix jobs all block the gate."""
        for job in self.dependencies:
            for outcome in ('failure', 'cancelled', 'skipped', 'success'):
                if outcome == self.successful_outcomes()[job]['result']:
                    continue
                with self.subTest(job=job, outcome=outcome):
                    outcomes = self.successful_outcomes()
                    outcomes[job]['result'] = outcome
                    result = self.run_gate(outcomes)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(f'{job}: {outcome}', result.stdout)

    def docs_outcomes(self):
        outcomes = self.successful_outcomes()
        outcomes['changes']['outputs'].update(docs_only='true', supplemental_campaigns='false')
        for job in self.dependencies:
            if job not in {'changes', 'tooling-contracts'}:
                outcomes[job]['result'] = 'skipped'
        return outcomes

    def test_preview_security_contracts_always_run_without_building_apks(self):
        step = self.named_step(self.tooling_contracts, "Test preview security and update contracts")
        self.assertNotIn("        if:", step)
        self.assertNotIn("continue-on-error:", step)
        self.assertIn("bash .github/scripts/test-pr-preview-contract.sh", step)
        self.assertIn("bash .github/scripts/test-pr-preview-validation.sh", step)
        self.assertNotIn("./gradlew", step)

    def test_slow_tooling_does_not_block_android_job_start(self):
        self.assertIn('    needs: changes\n', self.tooling_contracts.split('    steps:', 1)[0])
        for name in ('offline-zsp', 'build-contracts', 'compose-compiler',
                     'compile-tests', 'static-analysis', 'tests', 'secondary-variant'):
            job = self.job_block(self.workflow, name)
            self.assertIn('    needs: [changes, compile-tests]\n' if name == 'tests' else '    needs: changes\n', job)
            self.assertIn("needs.changes.outputs.docs_only != 'true'", job)
            if name == 'compose-compiler':
                self.assertIn("needs.changes.outputs.supplemental_campaigns != 'false'", job)
            self.assertNotIn('    needs: tooling-contracts', job)

    def test_docs_only_accepts_only_classified_skips(self):
        self.assertEqual(self.run_gate(self.docs_outcomes()).returncode, 0)
        for value in ('false', '', 'unexpected'):
            outcomes = self.docs_outcomes()
            outcomes['changes']['outputs']['docs_only'] = value
            self.assertNotEqual(self.run_gate(outcomes).returncode, 0)
        outcomes = self.docs_outcomes()
        outcomes['changes']['outputs'] = {}
        self.assertNotEqual(self.run_gate(outcomes).returncode, 0)

    def test_docs_classification_never_masks_failures_or_cancellations(self):
        for job in self.dependencies:
            for outcome in ('failure', 'cancelled'):
                outcomes = self.docs_outcomes()
                outcomes[job]['result'] = outcome
                self.assertNotEqual(self.run_gate(outcomes).returncode, 0)

    def test_docs_mode_cannot_be_used_for_master_pushes(self):
        result = subprocess.run(['bash', '-c', self.script],
                                env={**os.environ, 'JOB_RESULTS': json.dumps(self.docs_outcomes()),
                                     'CI_EVENT': 'push', 'ANDROID_CI_MODE': ''}, capture_output=True, check=False)
        self.assertNotEqual(result.returncode, 0)

    def test_campaign_deferral_is_explicit_and_cannot_mask_failed_reports(self):
        # PRs and the queue never run Compose reports; master pushes must.
        outcomes = self.successful_outcomes('push')
        outcomes['changes']['outputs']['supplemental_campaigns'] = 'false'
        outcomes['compose-compiler']['result'] = 'skipped'
        self.assertEqual(self.run_gate(outcomes, 'push').returncode, 0)
        for value in ('true', '', 'unexpected', None):
            outcomes['changes']['outputs']['supplemental_campaigns'] = value
            self.assertNotEqual(self.run_gate(outcomes, 'push').returncode, 0)
        outcomes['changes']['outputs']['supplemental_campaigns'] = 'false'
        for result in ('failure', 'cancelled'):
            outcomes['compose-compiler']['result'] = result
            self.assertNotEqual(self.run_gate(outcomes, 'push').returncode, 0)
        for event in ('pull_request', 'merge_group'):
            pr = self.successful_outcomes(event)
            self.assertEqual(pr['compose-compiler']['result'], 'skipped')
            self.assertEqual(self.run_gate(pr, event).returncode, 0, event)
            for result in ('failure', 'cancelled'):
                pr['compose-compiler']['result'] = result
                self.assertNotEqual(self.run_gate(pr, event).returncode, 0, (event, result))

    def test_campaigns_run_nightly_and_manual(self):
        """Nightly and manual runs keep their own concurrency scope."""
        for filename in ('android-ci.yml', 'android-repro-verify.yml'):
            workflow = WORKFLOW.with_name(filename).read_text()
            events = workflow.split('\non:\n', 1)[1].split('\nconcurrency:', 1)[0]
            self.assertIn('  schedule:\n', events)
            self.assertIn('  workflow_dispatch:', events)
            concurrency = workflow.split('\nconcurrency:\n', 1)[1].split('\n\n', 1)[0]
            self.assertIn('${{ github.event_name }}-', concurrency)
            self.assertIn('  pull_request:\n    branches: [master, develop]', events)
            self.assertIn('    types: [opened, synchronize, reopened, ready_for_review]\n', events)

    def test_drafts_defer_only_heavy_lanes(self):
        """Marking a draft ready re-runs CI; drafts keep primary lint/tests/style."""
        for job in (self.static_analysis, self.tests_job, self.changes, self.tooling_contracts):
            self.assertNotIn('github.event.pull_request.draft', job.split('    steps:', 1)[0])
        self.assertIn('!github.event.pull_request.draft', self.compose_compiler.split('    steps:', 1)[0])
        self.assertIn('!github.event.pull_request.draft', self.secondary.split('    steps:', 1)[0])
        self.assertNotIn('github.event.pull_request.draft', self.coverage.split('    steps:', 1)[0])
        self.assertNotIn('draft', self.named_step(self.coverage, 'Require every committed screenshot golden to be compared'))
        for name in ('Download shard coverage data', 'Coverage gate and report (Kover)',
                     'Runtime listener and viewport restoration coverage floors'):
            self.assertIn("${{ needs.changes.outputs.precheck != 'true' && "
                          "(!github.event.pull_request.draft || needs.changes.outputs.full_matrix == 'true') }}",
                          self.named_step(self.coverage, name))
        self.assertNotIn('draft', self.named_step(self.tests_job, 'Unit tests'))
        self.assertIn('PR_DRAFT: ${{ github.event.pull_request.draft == true }}', self.gate)

    def test_draft_aggregate_never_reports_the_required_context(self):
        """A ready run must not inherit a green draft result for the same head."""
        name = re.search(r'^    name: (.+)$', self.gate, re.MULTILINE).group(1)
        required = 'Compile, test, ktlint, detekt, Android lint'
        static, expression = name.split('${{', 1)
        self.assertEqual(static, required)
        draft, ready = re.fullmatch(
            r" github\.event\.pull_request\.draft && '([^']*)' \|\| '([^']*)' }}", expression).groups()
        self.assertNotEqual(static + draft, required)
        self.assertEqual(static + ready, required)

    def test_pull_requests_run_one_full_variant_and_compile_the_other(self):
        self.assertIn("github.event_name == 'pull_request'", self.secondary.split('    steps:', 1)[0])
        step = self.named_step(self.secondary, 'Compile Play and run its flavor-sensitive unit tests')
        self.assertIn(':app:testDevPlayDebugUnitTest', step)
        self.assertEqual(step.count(':app:compileDevPlayDebugAndroidTestKotlin'), 1)
        self.assertNotIn(':app:compileDevPlayDebugKotlin', step)
        self.assertNotIn(':app:compileDevPlayDebugUnitTestKotlin', step)
        self.assertNotIn(':app:assemble', step)
        self.assertNotIn(':app:compileDevZapstore', step)
        self.assertIn("grep -rlF 'BuildConfig.SELF_UPDATE_ENABLED' app/src/test/java", step)
        self.assertNotIn('grep -q', step)
        flavor_tests = [path for path in (APP_BUILD.parent / 'src/test/java').rglob('*.kt')
                        if 'BuildConfig.SELF_UPDATE_ENABLED' in path.read_text()]
        self.assertTrue(flavor_tests)

    def test_ready_pr_requires_secondary_variant(self):
        self.assertEqual(self.run_gate(self.successful_outcomes()).returncode, 0)
        for result in ('skipped', 'failure', 'cancelled'):
            outcomes = self.successful_outcomes()
            outcomes['secondary-variant']['result'] = result
            self.assertNotEqual(self.run_gate(outcomes).returncode, 0, result)

    def test_full_matrix_events_reject_the_pr_only_lane(self):
        for event in ('push', 'schedule', 'workflow_dispatch', 'merge_group'):
            with self.subTest(event=event):
                outcomes = self.successful_outcomes(event)
                self.assertEqual(self.run_gate(outcomes, event).returncode, 0)
                outcomes['secondary-variant']['result'] = 'success'
                self.assertNotEqual(self.run_gate(outcomes, event).returncode, 0)
                # A draft flag outside a PR event is never a reason to skip.
                draft = self.successful_outcomes(event)
                draft['compose-compiler']['result'] = 'skipped'
                self.assertNotEqual(self.run_gate(draft, event, 'true').returncode, 0)

    def test_draft_skips_are_accepted_only_for_draft_prs(self):
        draft = self.successful_outcomes(draft='true')
        self.assertEqual(self.run_gate(draft, draft='true').returncode, 0)
        self.assertNotEqual(self.run_gate(draft, draft='false').returncode, 0)
        for value in ('', 'unexpected'):
            self.assertNotEqual(self.run_gate(draft, draft=value).returncode, 0)
        for job in self.dependencies:
            for result in ('failure', 'cancelled'):
                with self.subTest(job=job, result=result):
                    bad = self.successful_outcomes(draft='true')
                    bad[job]['result'] = result
                    self.assertNotEqual(self.run_gate(bad, draft='true').returncode, 0)
        for job in ('changes', 'tooling-contracts', 'offline-zsp', 'build-contracts',
                    'static-analysis', 'tests'):
            bad = self.successful_outcomes(draft='true')
            bad[job]['result'] = 'skipped'
            self.assertNotEqual(self.run_gate(bad, draft='true').returncode, 0, job)

    def precheck_outcomes(self, draft='false'):
        outcomes = self.successful_outcomes(draft=draft)
        outcomes['changes']['outputs'].update(precheck='true', ci_mode='precheck', supplemental_campaigns='false')
        for job in ('static-analysis', 'secondary-variant', 'compose-compiler'):
            outcomes[job]['result'] = 'skipped'
        return outcomes

    def test_queue_precheck_accepts_only_its_exact_skip_set(self):
        for draft in ('true', 'false'):
            outcomes = self.precheck_outcomes(draft)
            self.assertEqual(self.run_gate(outcomes, draft=draft, mode='merge-queue').returncode, 0)
            for job in self.dependencies:
                for invalid in ('failure', 'cancelled', 'skipped', 'success'):
                    if invalid == outcomes[job]['result']:
                        continue
                    changed = json.loads(json.dumps(outcomes))
                    changed[job]['result'] = invalid
                    self.assertNotEqual(self.run_gate(changed, draft=draft, mode='merge-queue').returncode, 0,
                                        (draft, job, invalid))

    def test_precheck_cannot_satisfy_integration_or_inactive_queue(self):
        for event in ('merge_group', 'push', 'schedule', 'workflow_dispatch', 'unknown'):
            self.assertNotEqual(self.run_gate(self.precheck_outcomes(), event, mode='merge-queue').returncode, 0)
        for mode in ('', 'unknown', 'legacy'):
            self.assertNotEqual(self.run_gate(self.precheck_outcomes(), mode=mode).returncode, 0)
        for value in ('', 'unknown', None):
            outcomes = self.successful_outcomes()
            outcomes['changes']['outputs']['precheck'] = value
            self.assertNotEqual(self.run_gate(outcomes).returncode, 0)
        outcomes = self.precheck_outcomes()
        outcomes['changes']['outputs']['supplemental_campaigns'] = 'true'
        self.assertNotEqual(self.run_gate(outcomes, mode='merge-queue').returncode, 0)

    def test_develop_pr_and_post_merge_runs_enforce_their_own_lanes(self):
        """Keep the required check fast on ordinary PRs and full on merged commits."""
        events = self.workflow.split('\non:\n', 1)[1].split('\nconcurrency:', 1)[0]
        precheck = self.precheck_outcomes()
        self.assertEqual(self.run_gate(precheck, mode='develop-post-merge', base='develop').returncode, 0)
        self.assertNotEqual(self.run_gate(precheck, mode='develop-post-merge', base='master').returncode, 0)
        self.assertNotEqual(self.run_gate(precheck, 'push', mode='develop-post-merge', base='develop').returncode, 0)
        self.assertIn('  push:\n    branches: [master, develop]\n', events)
        full = self.successful_outcomes('push')
        self.assertEqual(self.run_gate(full, 'push', base='develop').returncode, 0)
        reused = self.reused_outcomes(full, 'push', self.PUSH_KEPT + ('compose-compiler',))
        self.assertNotEqual(self.run_gate(reused, 'push', base='develop').returncode, 0)

    def test_compile_pr_requires_compilation_style_and_tooling_on_develop_only(self):
        """Ordinary develop PRs fail if either distribution cannot compile."""
        outcomes = self.successful_outcomes()
        outcomes['changes']['outputs'].update(ci_mode='compile-pr', supplemental_campaigns='false')
        kept = {'changes', 'tooling-contracts', 'build-contracts', 'compile-tests'}
        for job in self.dependencies:
            if job not in kept:
                outcomes[job]['result'] = 'skipped'
        for draft in ('true', 'false'):
            self.assertEqual(self.run_gate(outcomes, draft=draft, mode='merge-queue', base='develop').returncode, 0)
        for event, base in (('pull_request', 'master'), ('push', 'develop'), ('merge_group', 'master')):
            self.assertNotEqual(self.run_gate(outcomes, event, mode='merge-queue', base=base).returncode, 0)
        self.assertNotEqual(self.run_gate(outcomes, base='develop', develop_mode='full').returncode, 0)
        for job in kept:
            for result in ('failure', 'cancelled', 'skipped'):
                broken = json.loads(json.dumps(outcomes))
                broken[job]['result'] = result
                self.assertNotEqual(self.run_gate(broken, mode='merge-queue', base='develop').returncode, 0, (job, result))

    def test_full_pr_matches_integration_and_does_not_accept_any_core_skip(self):
        for draft in ('true', 'false'):
            outcomes = self.successful_outcomes('merge_group')
            self.assertEqual(self.run_gate(outcomes, 'pull_request', draft=draft).returncode, 0)
            for job in self.dependencies:
                if job in {'secondary-variant', 'compose-compiler'}:
                    continue
                bad = json.loads(json.dumps(outcomes))
                bad[job]['result'] = 'skipped'
                self.assertNotEqual(self.run_gate(bad, draft=draft).returncode, 0, job)
        self.assertIn('timeout-minutes: 30', self.named_step(self.tests_job, 'Unit tests'))
        self.assertIn('timeout-minutes: 48', self.tests_job)

    def test_full_core_allows_only_explicit_supplemental_deferral(self):
        for event in ('pull_request', 'merge_group', 'push'):
            outcomes = self.successful_outcomes('merge_group')
            outcomes['changes']['outputs']['supplemental_campaigns'] = 'false'
            outcomes['compose-compiler']['result'] = 'skipped'
            self.assertEqual(self.run_gate(outcomes, event).returncode, 0)
            for job in ('tests', 'static-analysis', 'build-contracts', 'offline-zsp'):
                bad = json.loads(json.dumps(outcomes))
                bad[job]['result'] = 'skipped'
                self.assertNotEqual(self.run_gate(bad, event).returncode, 0, (event, job))
            for result in ('failure', 'cancelled', 'skipped'):
                bad = json.loads(json.dumps(outcomes))
                bad['compile-tests']['result'] = result
                self.assertNotEqual(self.run_gate(bad, event).returncode, 0)

    def test_queue_attempts_and_develop_push_commits_use_separate_concurrency(self):
        """An older develop push cannot cancel the latest commit's full check."""
        for filename in ('android-ci.yml', 'android-release-runtime.yml',
                         'android-repro-verify.yml', 'fuzz-pr.yml'):
            workflow = WORKFLOW.with_name(filename).read_text()
            concurrency = workflow.split('\nconcurrency:\n', 1)[1].split('\n\n', 1)[0]
            if filename == 'android-ci.yml':
                self.assertIn("(github.event_name == 'merge_group' && github.run_id) ||", concurrency)
                self.assertIn("(github.event_name == 'push' && github.ref == 'refs/heads/develop' && github.sha) ||",
                              concurrency)
            else:
                self.assertIn("github.event_name == 'merge_group' && github.run_id || github.ref", concurrency)
            self.assertIn("cancel-in-progress: ${{ github.event_name != 'merge_group' }}", concurrency)

    def test_live_label_observation_fails_closed_and_is_read_only(self):
        step = self.named_step(self.changes, 'Read current full-CI override')
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        self.assertIn('issues: read', self.changes)
        self.assertNotIn('issues: write', self.changes)
        self.assertIn('    types: [opened, synchronize, reopened, ready_for_review]\n', self.workflow)
        for body, status, expected in [('[[]]', '0', []),
                                       ('[[{"name":"ci:full"}]]', '0', ['ci:full']),
                                       ('not-json', '0', None), ('', '1', None)]:
            with tempfile.TemporaryDirectory() as directory:
                output = Path(directory) / 'output'
                result = subprocess.run(['bash', '-euo', 'pipefail', '-c',
                    'gh() { printf "%s" "$OBSERVED"; return "$API_STATUS"; }\n' + script],
                    env={**os.environ, 'GITHUB_OUTPUT': str(output), 'GH_REPO': 'example/repository',
                         'PR_NUMBER': '1', 'OBSERVED': body, 'API_STATUS': status}, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(json.loads(output.read_text().split('=', 1)[1]), expected)

    def test_full_draft_has_no_remaining_step_level_draft_deferral(self):
        for job in (self.build_contracts, self.compose_compiler, self.static_analysis,
                    self.tests_job, self.compile_tests, self.secondary, self.job_block(self.workflow, 'offline-zsp')):
            for line in job.split('    steps:', 1)[1].splitlines():
                if 'if:' in line and 'github.event.pull_request.draft' in line:
                    self.assertIn("needs.changes.outputs.full_matrix == 'true'", line)

    def test_test_compilation_is_isolated_by_flavor_and_shared_with_unit_shards(self):
        """Share build outputs only in lanes that compile and run JVM tests."""
        header = self.compile_tests.split('    steps:', 1)[0]
        self.assertIn('    needs: changes\n', header)
        self.assertIn("    if: needs.changes.outputs.docs_only != 'true' && needs.changes.outputs.reuse == 'none'\n",
                      header)
        self.assertNotIn('draft', header)
        self.assertIn("""needs.changes.outputs.ci_mode == 'legacy-pr' && '["Zapstore"]' || '["Zapstore", "Play"]'""",
                      header)
        self.assertIn('      fail-fast: false\n', header)
        self.assertIn('name: Compile test sources (${{ matrix.flavor }})', header)
        step = self.named_step(self.compile_tests, 'Compile main and test source sets')
        for source in ('', 'UnitTest', 'AndroidTest'):
            for language in ('Kotlin', 'JavaWithJavac'):
                self.assertIn(':app:compileDev${{ matrix.flavor }}Debug' + source + language, step)
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        package_step = self.named_step(self.compile_tests, 'Package new build-cache entries')
        package_script = textwrap.dedent(package_step.split('        run: |\n', 1)[1])
        with tempfile.TemporaryDirectory() as directory:
            gradle_home = Path(directory) / 'gradle-home'
            cache_dir = gradle_home / 'caches' / 'build-cache-1'
            cache_dir.mkdir(parents=True)
            (cache_dir / 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa').write_text('unused')
            (cache_dir / 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb').write_text('from-cache')
            (cache_dir / 'build-cache-1.lock').write_text('lock')
            (cache_dir / 'gc.properties').write_text('gc')
            wrapper = Path(directory) / 'gradlew'
            wrapper.write_text(
                '#!/bin/bash\n'
                'printf "%s\\n" "$@"\n'
                'sleep 0.05\n'
                'cat "$GRADLE_USER_HOME/caches/build-cache-1/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" > /dev/null\n'
                'printf "written" > "$GRADLE_USER_HOME/caches/build-cache-1/cccccccccccccccccccccccccccccccc"\n'
                'touch "$GRADLE_USER_HOME/caches/build-cache-1/build-cache-1.lock"\n'
            )
            wrapper.chmod(0o755)
            supervisor = Path(directory) / 'scripts' / 'run_unit_tests_with_diagnostics.py'
            supervisor.parent.mkdir(parents=True, exist_ok=True)
            supervisor.write_bytes((ROOT / 'scripts/run_unit_tests_with_diagnostics.py').read_bytes())
            env = {
                **os.environ,
                'RUNNER_TEMP': directory,
                'GRADLE_USER_HOME': str(gradle_home),
                # Supervisor deadline (5s) + cleanup completes well before the 45s outer watchdog.
                'JOB_DEADLINE_MONOTONIC': str(time.monotonic() + 5),
            }
            env.pop('UNIT_TEST_DEADLINE_MONOTONIC', None)
            result = subprocess.run(
                ['bash', '-euo', 'pipefail', '-c', script.replace('${{ matrix.flavor }}', 'Play')],
                cwd=directory, capture_output=True, text=True, env=env, timeout=45,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            tasks = [line for line in result.stdout.splitlines() if line.startswith(':app:')]
            self.assertEqual(len(tasks), 6)
            self.assertTrue(any('AndroidTest' in task for task in tasks))
            arguments = result.stdout.splitlines()
            self.assertIn('-Pkotlin.compiler.execution.strategy=in-process', arguments)
            gradle_jvmargs = next(arg for arg in arguments if arg.startswith('-Dorg.gradle.jvmargs='))
            self.assertEqual(gradle_jvmargs.split('=', 1)[1].split()[0], '-Xmx7g')
            pkg = subprocess.run(
                ['bash', '-euo', 'pipefail', '-c', package_script],
                cwd=directory, capture_output=True, text=True, env=env,
            )
            self.assertEqual(pkg.returncode, 0, pkg.stderr)
            self.assertIn('Packaged ', pkg.stdout)
            tar_listing = subprocess.run(
                ['tar', '-tf', str(Path(directory) / 'unit-compile-cache.tar')],
                check=True, capture_output=True, text=True,
            ).stdout.splitlines()
            packaged = {Path(entry).name for entry in tar_listing}
            self.assertIn('bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', packaged)
            self.assertIn('cccccccccccccccccccccccccccccccc', packaged)
            self.assertNotIn('build-cache-1.lock', packaged)
            self.assertNotIn('gc.properties', packaged)
            if 'Filesystem did not track access times' not in pkg.stdout:
                self.assertNotIn('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', packaged)
        with self.subTest(case='no_atime_fallback'), tempfile.TemporaryDirectory() as directory:
            gradle_home = Path(directory) / 'gradle-home'
            cache_dir = gradle_home / 'caches' / 'build-cache-1'
            cache_dir.mkdir(parents=True)
            for name in ('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                         'build-cache-1.lock', 'gc.properties'):
                (cache_dir / name).write_text(name)
            # A future compile-started timestamp forces the atime probe to report noatime.
            subprocess.run(['touch', '-t', '209901010000', str(Path(directory) / 'compile-started')], check=True)
            env = {**os.environ, 'RUNNER_TEMP': directory, 'GRADLE_USER_HOME': str(gradle_home)}
            pkg = subprocess.run(['bash', '-euo', 'pipefail', '-c', package_script],
                                 cwd=directory, capture_output=True, text=True, env=env)
            self.assertEqual(pkg.returncode, 0, pkg.stderr)
            self.assertIn('Filesystem did not track access times', pkg.stdout)
            tar_listing = subprocess.run(['tar', '-tf', str(Path(directory) / 'unit-compile-cache.tar')],
                                         check=True, capture_output=True, text=True).stdout.splitlines()
            self.assertEqual({Path(entry).name for entry in tar_listing},
                             {'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'})
        with self.subTest(case='empty_selection_fallback'), tempfile.TemporaryDirectory() as directory:
            gradle_home = Path(directory) / 'gradle-home'
            cache_dir = gradle_home / 'caches' / 'build-cache-1'
            cache_dir.mkdir(parents=True)
            for name in ('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                         'build-cache-1.lock', 'gc.properties'):
                entry = cache_dir / name
                entry.write_text(name)
                subprocess.run(['touch', '-t', '201001010000', str(entry)], check=True)
            subprocess.run(['touch', '-t', '202001010000', str(Path(directory) / 'compile-started')], check=True)
            env = {**os.environ, 'RUNNER_TEMP': directory, 'GRADLE_USER_HOME': str(gradle_home)}
            pkg = subprocess.run(['bash', '-euo', 'pipefail', '-c', package_script],
                                 cwd=directory, capture_output=True, text=True, env=env)
            self.assertEqual(pkg.returncode, 0, pkg.stderr)
            if 'Filesystem did not track access times' not in pkg.stdout:
                self.assertIn('No build-cache entries matched compile-started timestamp', pkg.stdout)
            tar_listing = subprocess.run(['tar', '-tf', str(Path(directory) / 'unit-compile-cache.tar')],
                                         check=True, capture_output=True, text=True).stdout.splitlines()
            self.assertEqual({Path(entry).name for entry in tar_listing},
                             {'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'})
        with self.subTest(case='missing_cache_dir'), tempfile.TemporaryDirectory() as directory:
            gradle_home = Path(directory) / 'gradle-home'
            (Path(directory) / 'compile-started').touch()
            env = {**os.environ, 'RUNNER_TEMP': directory, 'GRADLE_USER_HOME': str(gradle_home)}
            pkg = subprocess.run(['bash', '-euo', 'pipefail', '-c', package_script],
                                 cwd=directory, capture_output=True, text=True, env=env)
            self.assertEqual(pkg.returncode, 0, pkg.stderr)
            self.assertIn('has no entries to package', pkg.stdout)
            self.assertIn('Packaged 0 build-cache entries (', pkg.stdout)
            tar_listing = subprocess.run(['tar', '-tf', str(Path(directory) / 'unit-compile-cache.tar')],
                                         check=True, capture_output=True, text=True).stdout.splitlines()
            self.assertEqual(tar_listing, [])
        upload = self.named_step(self.compile_tests, 'Share compiled outputs with the unit shards')
        shared = "(needs.changes.outputs.precheck != 'true' || matrix.flavor == 'Zapstore')"
        self.assertIn(shared, upload)
        self.assertIn(shared, package_step)
        self.assertIn('name: unit-compile-cache-${{ matrix.flavor }}', upload)
        self.assertIn('retention-days: 1', upload)
        self.assertIn('overwrite: true', upload)
        self.assertIn('-newer "$RUNNER_TEMP/compile-started"', package_step)
        self.assertIn('-anewer "$RUNNER_TEMP/compile-started"', package_step)
        self.assertIn('    needs: [changes, compile-tests]\n', self.tests_job)
        download = self.named_step(self.tests_job, 'Download compiled outputs')
        self.assertIn('name: unit-compile-cache-${{ matrix.flavor }}', download)
        # An expired artifact on a shard re-run falls back to compiling from source.
        self.assertIn('continue-on-error: true', download)
        self.assertIn("if: steps.compiled-outputs.outcome == 'success'",
                      self.named_step(self.tests_job, 'Add compiled outputs to the build cache'))
        steps = self.tests_job.split('    steps:', 1)[1]
        self.assertLess(steps.index('- name: Set up Gradle'), steps.index('- name: Add compiled outputs to the build cache'))
        self.assertLess(steps.index('- name: Add compiled outputs to the build cache'), steps.index('- name: Unit tests'))
        self.assertIn('--max-workers=1', step)
        self.assertIn('--no-daemon', step)
        self.assertNotIn('assemble', step)
        self.assertIn('timeout-minutes: 28', step)
        self.assertIn("needs.changes.outputs.full_matrix != 'true' && 56 || 42", self.compile_tests)
        checkout = self.named_step(self.compile_tests, 'Checkout')
        self.assertIn('fetch-depth: 2', checkout)
        changes_checkout = self.named_step(self.changes, 'Checkout')
        self.assertIn('fetch-depth: 0', changes_checkout)
        self.assertIn('filter: blob:none', changes_checkout)
        contracts_checkout = self.named_step(self.build_contracts, 'Checkout')
        self.assertIn('fetch-depth: 2', contracts_checkout)
        changed = self.named_step(self.compile_tests, 'Verify changed JVM test classes')
        self.assertIn("github.base_ref == 'develop' && needs.changes.outputs.full_matrix != 'true'", changed)
        self.assertIn('needs.changes.outputs.pr_base', changed)
        self.assertIn('matrix.flavor', changed)
        self.assertNotIn('continue-on-error', changed)
        tooling = self.named_step(self.build_contracts, 'Compile (Kotlin)')
        self.assertNotIn('AndroidTestKotlin', tooling)
        self.assertIn(':app:compileDevPlayDebugAndroidTestKotlin', self.secondary)
        suite = self.named_step(self.tests_job, 'Unit tests')
        self.assertNotIn('AndroidTestKotlin', suite)
        self.assertNotIn('AndroidTestJavaWithJavac', suite)
        self.assertIn('./gradlew "${extra_tasks[@]}" :app:testDev', suite)
        self.assertIn(':benchmark:compileDevZapstoreBenchmarkReleaseKotlin', tooling)
        self.assertIn(':benchmark:assembleDevZapstoreBenchmarkRelease', tooling)
        precheck = tooling.split('if [[ "$CI_PRECHECK" == true ]]; then', 1)[1].split('else', 1)[0]
        self.assertNotIn('assemble', precheck)
        self.assertIn("needs.changes.outputs.precheck == 'true'", self.build_contracts)
        for job in (self.static_analysis, self.compose_compiler):
            self.assertIn("needs.changes.outputs.precheck != 'true'", job.split('    steps:', 1)[0])
        self.assertIn("needs.changes.outputs.ci_mode == 'legacy-pr'", self.secondary.split('    steps:', 1)[0])
        # Prechecks run the Zapstore screenshot shards and the golden check; Kover stays at integration.
        self.assertNotIn('precheck', self.tests_job.split('    steps:', 1)[0])
        self.assertNotIn('precheck', self.coverage.split('    steps:', 1)[0])
        self.assertIn("cancel-in-progress: ${{ github.event_name != 'merge_group' }}", self.workflow)
        for name in ('Upload reports', 'Upload Gradle timing reports',
                     'Verify selected dependency security floors'):
            self.named_step(self.compile_tests, name)
        self.assertIn('android-ci-reports-compile-tests-${{ matrix.flavor }}', self.compile_tests)
        # AIDL header normalization keeps compile*Kotlin and compile*JavaWithJavac cache keys stable across jobs.
        app_build = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertIn('name.startsWith("compile") && name.endsWith("Aidl")', app_build)
        self.assertIn('inputs.property("aidlHeaderNormalized", "v1")', app_build)
        self.assertIn(' * Using: aidl', app_build)
        regex_match = re.search(r'val usingHeader = Regex\("((?:\\.|[^"\\])*)"\)', app_build)
        self.assertIsNotNone(regex_match)
        pattern = regex_match.group(1).replace('\\\\', '\\')
        sample_aidl_java = (
            '/*\n'
            ' * This file is auto-generated.  DO NOT MODIFY.\n'
            ' * Using: /usr/local/lib/android/sdk/build-tools/36.0.0/aidl '
            '-I/home/runner/.gradle/caches/9.9.4/transforms/deadbeef/transformed/core/aidl '
            '-d/tmp/aidl1721858766120680104.d /home/runner/work/app/src/main/aidl/dev/davidv/translator/ErrorType.aidl\n'
            ' *\n'
            ' * DO NOT CHECK THIS FILE INTO A CODE TREE (e.g. git, etc..).\n'
            ' */\n'
            'package dev.davidv.translator;\n'
            'public @interface ErrorType {}\n'
        )
        normalized = re.sub(pattern, ' * Using: aidl', sample_aidl_java)
        self.assertNotIn('/tmp/aidl', normalized)
        self.assertNotIn('/home/runner', normalized)
        self.assertIn('\n * Using: aidl\n', normalized)
        self.assertIn('package dev.davidv.translator;\npublic @interface ErrorType {}\n', normalized)

    def run_recorded_step(self, job, step_name, flavor, precheck, full, shard='0', touched=(), summaries=None,
                          extra_files=()):
        """Run one workflow step with a Gradle wrapper that prints its arguments.

        The checkout is a git repository whose head commit adds the touched paths to its base.
        The wrapper writes its arguments as the flavor's Roborazzi summary; when given a list,
        summaries receives the summary the step leaves behind.
        """
        step = self.named_step(job, step_name)
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        script = script.replace('${{ matrix.flavor }}', flavor)
        summary = f'app/build/test-results/roborazzi/dev{flavor}Debug/results-summary.json'
        with tempfile.TemporaryDirectory() as directory:
            wrapper = Path(directory) / 'gradlew'
            wrapper.write_text(f'#!/bin/bash\nmkdir -p {Path(summary).parent}\n'
                               f'printf "%s\\n" "$@" | tee {summary}\n')
            wrapper.chmod(0o755)
            for relative in ('scripts/run_unit_tests_with_diagnostics.py',
                             'scripts/check_screenshot_baseline_owners.py',
                             'config/screenshot-baseline-owners.txt'):
                copy = Path(directory) / relative
                copy.parent.mkdir(exist_ok=True)
                copy.write_bytes((ROOT / relative).read_bytes())
            for relative, content in extra_files:
                target = Path(directory) / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(content)
            git = ['git', '-C', directory, '-c', 'user.name=ci', '-c', 'user.email=ci@example.invalid',
                   '-c', 'commit.gpgsign=false']
            subprocess.run([*git, 'init', '-q'], check=True)
            subprocess.run([*git, 'add', '-A'], check=True)
            subprocess.run([*git, 'commit', '-qm', 'base'], check=True)
            base = subprocess.run([*git, 'rev-parse', 'HEAD'], check=True, capture_output=True, text=True).stdout.strip()
            for relative in touched:
                (Path(directory) / relative).parent.mkdir(parents=True, exist_ok=True)
                (Path(directory) / relative).write_text('// touched\n')
            subprocess.run([*git, 'add', '-A'], check=True)
            subprocess.run([*git, 'commit', '-qm', 'pr', '--allow-empty'], check=True)
            runner_temp = Path(directory) / 'runner-temp'
            runner_temp.mkdir()
            result = subprocess.run(['bash', '-euo', 'pipefail', '-c', script],
                cwd=directory, capture_output=True, text=True, timeout=45,
                env={**os.environ, 'CI_PRECHECK': precheck, 'CI_FULL_MATRIX': full,
                     'GRADLE_USER_HOME': str(Path(directory) / 'gradle-home'),
                     # Supervisor deadline (5s) + cleanup completes well before the 45s outer watchdog.
                     'JOB_DEADLINE_MONOTONIC': str(time.monotonic() + 5),
                     'ORG_GRADLE_PROJECT_ciTestShard': shard, 'ORG_GRADLE_PROJECT_ciTestShardCount': '6',
                     'PR_BASE_SHA': base, 'RUNNER_TEMP': str(runner_temp)})
            if summaries is not None:
                summaries.append((Path(directory) / summary).read_text().splitlines())
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout.splitlines()

    def test_precheck_unit_shards_verify_goldens_and_source_guards(self):
        """PR prechecks run hosted screenshots, invariant registration and source size guards."""
        registry = (ROOT / 'config/screenshot-baseline-owners.txt').read_text()
        expected = [*gradle_test_args(registry), '--tests', 'dev.ipf.whitenoise.android.InvariantGateRegistryTest',
                    '--tests', 'dev.ipf.whitenoise.android.SourceFileSizeRatchetTest']
        for shard in ('0', '5'):
            arguments = self.run_recorded_step(self.tests_job, 'Unit tests', 'Zapstore', 'true', 'false', shard)
            task = arguments.index(':app:testDevZapstoreDebugUnitTest')
            self.assertEqual(arguments[task + 1:task + 1 + len(expected)], expected)
            self.assertEqual(arguments.count('--tests'), expected.count('--tests'))
            self.assertIn('-Proborazzi.test.verify=true', arguments)
            self.assertFalse([argument for argument in arguments if 'kover' in argument.lower()], shard)
        # A touched class registered by method runs whole in a second, unsharded run on shard 0;
        # the registry run's summary is restored as the coverage evidence.
        mixed = 'app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationReverseDragSelectionTest.kt'
        whole = ['--tests', '*.ConversationReverseDragSelectionTest']
        self.assertEqual(touched_class_args(registry, [mixed]), whole)
        summaries = []
        arguments = self.run_recorded_step(self.tests_job, 'Unit tests', 'Zapstore', 'true', 'false',
                                           touched=[mixed], summaries=summaries)
        task = ':app:testDevZapstoreDebugUnitTest'
        self.assertEqual(arguments.count(task), 2)
        second = arguments[len(arguments) - arguments[::-1].index(task) - 1:]
        self.assertEqual(second[1:3], whole)
        self.assertEqual(second.count('--tests'), 1)
        self.assertIn('-Proborazzi.test.verify=true', second)
        self.assertEqual(len(summaries), 1)
        self.assertEqual(summaries[0][:1 + len(expected)], [task, *expected])
        self.assertNotIn(whole[1], summaries[0])
        self.assertEqual(self.run_recorded_step(self.tests_job, 'Unit tests', 'Zapstore', 'true', 'false', '5',
                                                touched=[mixed]).count(task), 1)
        self.assertIn('fetch-depth: 2', self.named_step(self.tests_job, 'Checkout'))
        for flavor, full in (('Zapstore', 'false'), ('Zapstore', 'true'), ('Play', 'true')):
            arguments = self.run_recorded_step(self.tests_job, 'Unit tests', flavor, 'false', full)
            self.assertNotIn('--tests', arguments, (flavor, full))
            self.assertEqual('Zapstore' == flavor, ':app:koverGenerateArtifactDevZapstoreDebug' in arguments)
        for name in ('Upload shard coverage data', 'Pack Kover class directories', 'Upload Kover class directories'):
            self.assertIn("needs.changes.outputs.precheck != 'true'", self.named_step(self.tests_job, name))
        upload = self.named_step(self.tests_job, 'Upload reports')
        self.assertIn('if: always()', upload)
        self.assertIn('app/build/outputs/roborazzi/', upload)
        # A registry gap fails the precheck: coverage compares the shards' union, without Kover.
        steps = re.findall(r'^      - name: (.+)$', self.coverage, re.MULTILINE)
        ungated = {'Checkout', 'Clean workspace before checkout retry', 'Checkout (retry)',
                   'Download shard golden comparison evidence',
                   'Require every committed screenshot golden to be compared',
                   'Upload coverage report', 'Upload Gradle timing reports'}
        self.assertLess(ungated, set(steps))
        for name in set(steps) - ungated:
            self.assertIn("if: ${{ needs.changes.outputs.precheck != 'true' && ", self.named_step(self.coverage, name), name)
        for name in ungated - {'Upload coverage report', 'Upload Gradle timing reports'}:
            self.assertNotIn('precheck', self.named_step(self.coverage, name), name)

    def test_instrumented_compile_tasks_have_one_owner_per_mode(self):
        """Execute real task selectors with a recording wrapper, never Android tooling."""
        secondary_fixture = (
            ('app/src/test/java/dev/ipf/whitenoise/android/PlayFlavorTest.kt',
             'val enabled = BuildConfig.SELF_UPDATE_ENABLED\n'),
        )
        for mode, precheck, full, compile_flavors, test_flavors, include_tooling, include_secondary in (
            ('compile-pr', 'false', 'false', ('Zapstore', 'Play'), (), False, False),
            ('precheck', 'true', 'false', ('Zapstore', 'Play'), ('Zapstore',), True, False),
            ('legacy-pr', 'false', 'false', ('Zapstore',), ('Zapstore',), True, True),
            ('full', 'false', 'true', ('Zapstore', 'Play'), ('Zapstore', 'Play'), True, False),
        ):
            owners = []
            for flavor in compile_flavors:
                arguments = self.run_recorded_step(
                    self.compile_tests, 'Compile main and test source sets', flavor, precheck, full,
                )
                owners.extend(argument for argument in arguments
                              if argument.endswith(('AndroidTestKotlin', 'AndroidTestJavaWithJavac')))
            if include_tooling:
                arguments = self.run_recorded_step(
                    self.build_contracts, 'Compile (Kotlin)', 'Zapstore', precheck, full,
                )
                owners.extend(argument for argument in arguments
                              if argument.endswith(('AndroidTestKotlin', 'AndroidTestJavaWithJavac')))
            for flavor in test_flavors:
                arguments = self.run_recorded_step(self.tests_job, 'Unit tests', flavor, precheck, full)
                owners.extend(argument for argument in arguments
                              if argument.endswith(('AndroidTestKotlin', 'AndroidTestJavaWithJavac')))
            if include_secondary:
                arguments = self.run_recorded_step(
                    self.secondary, 'Compile Play and run its flavor-sensitive unit tests', 'Play', precheck, full,
                    extra_files=secondary_fixture,
                )
                owners.extend(argument for argument in arguments
                              if argument.endswith(('AndroidTestKotlin', 'AndroidTestJavaWithJavac')))
            expected = [
                f':app:compileDev{flavor}DebugAndroidTest{compiler}'
                for flavor in compile_flavors
                for compiler in ('Kotlin', 'JavaWithJavac')
            ]
            if include_secondary:
                expected.append(':app:compileDevPlayDebugAndroidTestKotlin')
            self.assertEqual(owners, expected, (mode, precheck, full))

    def test_missing_or_extra_dependency_evidence_blocks(self):
        for job in self.dependencies:
            outcomes = self.successful_outcomes()
            del outcomes[job]
            self.assertNotEqual(self.run_gate(outcomes).returncode, 0)
        outcomes = self.successful_outcomes()
        outcomes['unexpected'] = {'result': 'success', 'outputs': {}}
        self.assertNotEqual(self.run_gate(outcomes).returncode, 0)

    def test_empty_results_do_not_pass_vacuously(self):
        """Absent dependency evidence must never produce a green aggregate."""
        self.assertNotEqual(self.run_gate({}).returncode, 0)

    def test_robolectric_module_openings_apply_to_all_test_jvms(self):
        """JDK 17+ access is needed by unit, screenshot and custom replay tests."""
        test_tasks = self.app_build.split('tasks.withType<Test>().configureEach {', 1)[1]
        test_tasks = test_tasks.split('\ntasks.register<Test>', 1)[0]
        for module in (
            'java.base/java.lang',
            'java.base/java.util',
            'java.base/java.io',
            'java.base/java.net',
            'java.base/java.security',
            'java.base/java.text',
            'java.base/jdk.internal.access',
            'java.desktop/java.awt.font',
            'jdk.compiler/com.sun.tools.javac.api',
        ):
            with self.subTest(module=module):
                self.assertIn(f'"--add-opens={module}=ALL-UNNAMED"', test_tasks)
        self.assertIn('    jvmArgs(\n', test_tasks)

    def test_invariant_gate_registry_is_an_input_of_every_test_task(self):
        """A registry-only edit must re-run InvariantGateRegistryTest instead of reusing cached test results."""
        test_tasks = self.app_build.split('tasks.withType<Test>().configureEach {', 1)[1]
        test_tasks = test_tasks.split('\ntasks.register<Test>', 1)[0]
        match = re.search(
            r'\n    inputs\s*\.files\(\s*rootProject\.file\("docs/invariant-gates\.md"\),'
            r'\s*rootProject\.fileTree\("docs/invariant-gates"\),\s*\)'
            r'\s*\.withPropertyName\("invariantGateRegistry"\)'
            r'\s*\.withPathSensitivity\(PathSensitivity\.RELATIVE\)',
            test_tasks,
        )
        self.assertIsNotNone(match, 'declare the registry as a top-level input of the shared Test configuration')

    def test_instrumented_invariant_gates_are_an_input_of_every_test_task(self):
        """Every instrumented Kotlin path can be registered, so deletions must invalidate cached validation."""
        test_tasks = self.app_build.split('tasks.withType<Test>().configureEach {', 1)[1]
        test_tasks = test_tasks.split('\ntasks.register<Test>', 1)[0]
        match = re.search(
            r'\n    inputs\s*\.files\(rootProject\.fileTree\("app/src/androidTest"\) \{ include\("\*\*/\*\.kt"\) \}\)'
            r'\s*\.withPropertyName\("instrumentedInvariantGates"\)'
            r'\s*\.withPathSensitivity\(PathSensitivity\.RELATIVE\)',
            test_tasks,
        )
        self.assertIsNotNone(match, 'declare the instrumented gate tree as a top-level input of the shared Test configuration')

    def test_proposed_invariant_gate_checker_tests_run_in_android_ci(self):
        """The gate workflow tests only the base checker, so a changed checker must be tested on its own tree."""
        step = self.named_step(self.tooling_contracts, 'Test PR GitHub scripts')
        self.assertIn('.github/scripts/check-invariant-gate.test.js', step)
        self.assertNotIn('continue-on-error', step)

    def test_missing_result_is_rejected(self):
        """An unexpected dependency schema fails closed."""
        outcomes = self.successful_outcomes()
        outcomes[self.dependencies[0]] = {'outputs': {}}
        self.assertNotEqual(self.run_gate(outcomes).returncode, 0)


class RuntimeListenerCoverageTest(unittest.TestCase):
    """Reject missing coverage and prove pure cancellation tests are insufficient."""

    def report(self, counters, extra=''):
        classes = ''.join(
            f'<class name="{name}"><counter type="LINE" covered="{covered}" missed="{missed}"/>'
            f'{extra}</class>' for name, covered, missed in counters
        )
        return io.StringIO(f'<report><package name="state">{classes}</package></report>')

    def test_measured_production_coverage_passes_without_double_counting_methods(self):
        report = self.report([(OWNER, 15, 1), (OWNER + '$cleanup', 1, 0)],
                             '<method><counter type="LINE" covered="0" missed="999"/></method>')
        self.assertEqual(check_coverage(report), (16, 17))

    def test_pure_owner_tests_do_not_satisfy_resource_coverage(self):
        with self.assertRaisesRegex(ValueError, '10/17'):
            check_coverage(self.report([(OWNER, 10, 6), (OWNER + '$cleanup', 0, 1)]))

    def test_missing_empty_or_generated_only_owner_is_rejected(self):
        for counters in ([], [(OWNER, 0, 0)], [(OWNER + '$cleanup', 1, 0)],
                         [(OWNER + 'Unrelated', 100, 0)]):
            with self.subTest(counters=counters), self.assertRaises(ValueError):
                check_coverage(self.report(counters))

    def test_unrelated_classes_cannot_inflate_coverage(self):
        with self.assertRaises(ValueError):
            check_coverage(self.report([(OWNER, 9, 8), (OWNER + 'Unrelated', 1000, 0)]))

    def test_invalid_or_missing_class_counters_are_rejected(self):
        for covered in ('-1', '1.5', '', 'NaN'):
            with self.subTest(covered=covered), self.assertRaises(ValueError):
                check_coverage(self.report([(OWNER, covered, 1)]))
        for counter in ('', '<counter type="LINE" covered="16" missed="1"/>' * 2):
            with self.subTest(counter=counter), self.assertRaises(ValueError):
                check_coverage(io.StringIO(
                    f'<report><package><class name="{OWNER}">{counter}</class></package></report>'
                ))


if __name__ == '__main__':
    unittest.main()
