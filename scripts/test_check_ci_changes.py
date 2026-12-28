"""Regressions for code hiding in apparently documentation-only diffs."""

import subprocess
import contextlib
import io
import json
import os
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

from scripts.check_ci_changes import (
    changed_jvm_tests, complete_diff, docs_only_diff, screenshot_inputs_diff, supplemental_campaigns_diff,
    validation_selection, main,
)
from scripts.run_changed_jvm_tests import unverified_classes


def entry(path, old='100644', new='100644', status='M', old_blob=None):
    """Build a raw Git diff entry, optionally backed by an actual prior blob."""
    before = old_blob or ('0' if status == 'A' else 'a') * 40
    return f':{old} {new} {before} {"b" * 40} {status}\0{path}\0'.encode()


def added_entry(path):
    """Build an added-file diff entry without a prior blob."""
    return entry(path, old='000000', status='A')


def cli_outputs(event, mode='', labels=None, raw=None, base='a' * 40, head='b' * 40, observe=False, branch=None,
                develop_mode=''):
    """Exercise the emitted contract and require one complete-diff observation."""
    stdout = io.StringIO()
    if branch is None:
        branch = 'develop' if mode == 'develop-post-merge' else 'master'
    environment = {'ANDROID_CI_MODE': mode, 'CI_CURRENT_LABELS': json.dumps(labels), 'CI_BASE_REF': branch,
                   'ANDROID_DEVELOP_CI_MODE': develop_mode}
    with patch.dict(os.environ, environment, clear=True), contextlib.redirect_stdout(stdout), \
         patch('sys.argv', ['classifier', '--event', event, f'--base={base}', f'--head={head}']):
        if observe:
            main()
        else:
            with patch('scripts.check_ci_changes.checked_out_pr_merge', return_value=(base, head)), \
                 patch('scripts.check_ci_changes.complete_diff', return_value=raw) as diff:
                main()
                diff.assert_called_once_with(event, base, head)
    return dict(line.split('=', 1) for line in stdout.getvalue().splitlines())


def precheck_mode(event, mode, labels, raw):
    return cli_outputs(event, mode, labels, raw)['precheck'] == 'true'


def validation_mode(event, mode, labels, raw):
    return cli_outputs(event, mode, labels, raw)['ci_mode']


def classify(event, base, head):
    """Check whether the real Git diff qualifies for docs-only validation."""
    return validation_selection(event, '', None, complete_diff(event, base, head))['docs_only'] == 'true'


def supplemental_campaigns(event, base, head):
    """Check whether the real Git diff requires supplemental campaigns."""
    return validation_selection(event, '', None, complete_diff(event, base, head))['supplemental_campaigns'] == 'true'


class CiChangesTest(unittest.TestCase):
    def test_only_exact_master_queue_setting_enables_the_precheck(self):
        """Case variants and internal develop mode names retain master legacy checks."""
        ordinary = entry('app/src/main/java/example/Store.kt')
        for setting in ('MERGE-QUEUE', 'Merge-Queue', 'develop-post-merge', 'merge-queue '):
            with self.subTest(setting=setting):
                self.assertEqual(cli_outputs('pull_request', setting, [], ordinary, branch='master')['ci_mode'],
                                 'legacy-pr')
        self.assertEqual(cli_outputs('pull_request', 'merge-queue', [], ordinary, branch='master')['ci_mode'],
                         'precheck')

    def test_android_security_xml_requires_full_ci_in_all_source_sets(self):
        """Manifest-linked policies default to full CI across source sets and qualifiers."""
        for source in ('main', 'debug', 'staging'):
            for path in ('xml/network_security_config.xml', 'xml-v24/file_paths.xml',
                         'xml/backup_rules.xml', 'xml/data_extraction_rules.xml', 'xml/new_policy.xml'):
                raw = entry(f'app/src/{source}/res/{path}')
                with self.subTest(source=source, path=path):
                    self.assertEqual(cli_outputs('pull_request', '', [], raw, branch='develop')['ci_mode'], 'full')
        values = entry('app/src/main/res/values/strings.xml')
        self.assertEqual(cli_outputs('pull_request', '', [], values, branch='develop')['ci_mode'], 'precheck')

    def test_agent_guidance_and_adapters_keep_conservative_classification(self):
        documentation = entry("README.md")
        self.assertEqual("true", cli_outputs("pull_request", "", [], documentation)["docs_only"])
        guidance = (
            entry(".agents/skills/change-validation/SKILL.md"),
            entry(".github/copilot-instructions.md"),
            entry(".claude/skills", old="120000", new="120000"),
            entry("README.md", new="100755"),
            entry("unknown.txt"),
        )
        for raw in guidance:
            for diff in (raw, documentation + raw):
                with self.subTest(diff=diff):
                    values = cli_outputs("pull_request", "merge-queue", [], diff)
                    self.assertEqual("false", values["docs_only"])
                    self.assertEqual("full", values["ci_mode"])
        self.assertEqual("full", validation_mode("merge_group", "merge-queue", [], documentation))

    def test_native_build_inputs_keep_full_supplemental_and_tooling_validation(self):
        """Native build inputs keep full supplemental and tooling validation."""
        for path in ('native/media-decoder/media_decoder.cpp', 'native/media-decoder/lock.json',
                     'native/media-decoder/exports.map', 'scripts/prepare_media_decoder.py'):
            for event in ('pull_request', 'merge_group', 'push', 'schedule', 'workflow_dispatch'):
                with self.subTest(path=path, event=event):
                    values = cli_outputs(event, 'merge-queue', [], entry(path))
                    self.assertEqual('full', values['ci_mode'])
                    self.assertEqual('false', values['precheck'])
                    self.assertEqual('false', values['docs_only'])
                    self.assertEqual('true', values['supplemental_campaigns'])
                    self.assertEqual('true', values['tooling_regressions'])
        ordinary = cli_outputs('pull_request', 'merge-queue', [],
                               entry('app/src/main/java/example/Screen.kt'))
        self.assertEqual('precheck', ordinary['ci_mode'])
        self.assertEqual('false', ordinary['supplemental_campaigns'])

    def test_develop_prs_select_static_visual_or_full_checks(self):
        """Known nonvisual inputs compile while screenshot owners select hosted goldens."""
        ordinary = entry('app/src/main/java/example/core/Repository.kt')
        for event, labels, diff, expected in (
            ('pull_request', [], ordinary, 'compile-pr'),
            ('pull_request', [], ordinary + entry('app/src/main/java/example/ui/Screen.kt'), 'precheck'),
            ('pull_request', [], entry('app/src/main/java/example/translation/ComposerTranslation.kt'), 'precheck'),
            ('pull_request', [], entry('app/src/main/java/example/share/ImportedShareShelf.kt'), 'precheck'),
            ('pull_request', [], entry('app/src/main/java/example/audio/tts/TtsTrustWarning.kt'), 'precheck'),
            ('pull_request', [], entry('app/src/main/res/values/strings.xml'), 'precheck'),
            ('pull_request', [], entry('app/src/main/java/example/MainActivityWindowTheme.kt'), 'precheck'),
            ('pull_request', [], entry('config/maestro-screen-assertions.json'), 'compile-pr'),
            ('pull_request', [],
             entry('app/src/main/java/example/ui/Screen.kt') + entry('config/maestro-screen-assertions.json'),
             'precheck'),
            ('pull_request', [], added_entry('app/src/test/java/dev/ipf/whitenoise/android/ui/screenshot/'
                                       'ConversationMuteSettingsScreenshotTest.kt'), 'precheck'),
            ('pull_request', [], added_entry('app/src/test/java/dev/ipf/whitenoise/android/state/PendingSendDraftPresentationTest.kt'),
             'precheck'),
            ('pull_request', [], added_entry('app/src/testZapstore/java/dev/ipf/whitenoise/android/updates/AndroidAbiTest.kt'),
             'compile-pr'),
            ('pull_request', [], entry('app/src/testSupport/kotlin/example/SharedFixture.kt'), 'full'),
            ('pull_request', [], entry('app/src/androidTest/java/example/DeviceTest.kt'), 'full'),
            ('pull_request', [], entry('app/src/androidTestPlay/java/example/DeviceTest.kt'), 'full'),
            ('pull_request', [], entry('app/src/test/snapshots/screen.png'), 'precheck'),
            ('pull_request', [], entry('README.md'), 'compile-pr'),
            ('pull_request', ['ci:full'], ordinary, 'full'),
            ('pull_request', None, ordinary, 'full'),
            ('pull_request', [], None, 'full'),
            ('pull_request', [], entry('app/src/main/marmotkit/MARMOT_VERSION'), 'full'),
            ('pull_request', [], entry('.github/workflows/android-ci.yml'), 'full'),
            ('push', None, ordinary, 'full'),
            ('merge_group', [], ordinary, 'full'),
        ):
            with self.subTest(event=event, labels=labels, diff=diff):
                self.assertEqual(validation_mode(event, 'develop-post-merge', labels, diff), expected)

    def test_screenshot_inputs_include_shared_harnesses_and_registered_owners(self):
        """Check the screenshot decision separately from the changed-JVM full fallback."""
        for path in (
            'app/src/test/java/example/ScreenScreenshotTest.kt',
            'app/src/test/java/example/ui/screenshot/ScreenshotHarness.kt',
            'app/src/test/java/example/ui/chats/AvatarScreenshotFixtures.kt',
            'app/src/test/java/example/ui/FeatureScreenshotHarness.kt',
            'app/src/test/java/example/ui/UiOtherFixtures.kt',
            'app/src/test/java/example/state/SharedScreenshotFixture.kt',
            'app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatOrganizationOwnerTest.kt',
            'app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationReactionArtworkTest.kt',
        ):
            with self.subTest(path=path):
                self.assertTrue(screenshot_inputs_diff(entry(path)))

    def test_screenshot_inputs_exclude_nonvisual_leaf_ui_tests(self):
        """A nonvisual UI test alone does not require the screenshot lane."""
        self.assertFalse(screenshot_inputs_diff(entry(
            'app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/VideoTileCacheProbeReadinessTest.kt',
        )))

    def test_screenshot_inputs_include_ui_tests_with_shared_helpers_or_unreadable_sources(self):
        """A leaf UI test needs the screenshot lane when its source may contain shared helpers."""
        rel_path = 'app/src/test/java/example/ui/LeafBehaviorTest.kt'
        cases = (
            ('private_only', 'package example.ui\nclass LeafBehaviorTest {\n  fun ok() {}\n}\n'
             'private class Helper(val x: Int)\n', False),
            ('internal_fun', 'package example.ui\nclass LeafBehaviorTest {}\ninternal fun sharedFixture() = 1\n', True),
            ('internal_val', 'package example.ui\nclass LeafBehaviorTest {}\ninternal val sharedFixture = 1\n', True),
            ('public_object', 'package example.ui\nclass LeafBehaviorTest {}\nobject SharedHelper\n', True),
            ('helper_class', 'package example.ui\nclass LeafBehaviorTest {}\nclass SharedHelper\n', True),
            ('companion_helper', 'package example.ui\nclass LeafBehaviorTest {\n'
             '  companion object { fun fixture() = 1 }\n}\n', True),
            ('missing_file', None, True),
        )
        for label, source, expected in cases:
            with self.subTest(case=label), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                if source is not None:
                    target = root / rel_path
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_text(source, encoding='utf-8')
                with patch('scripts.check_ci_changes.REPO_ROOT', root):
                    self.assertEqual(screenshot_inputs_diff(entry(rel_path)), expected)

    def test_changed_jvm_selection_uses_all_test_classes_and_their_flavors(self):
        """Select all standalone tests for the source set that compiles them."""
        common = 'app/src/test/java/example/Fixture.kt'
        zapstore = 'app/src/testZapstore/java/example/ZapstoreTest.java'
        play = 'app/src/testPlay/java/example/PlayTest.kt'
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            for path, body in (
                (common, 'package another.pkg\nclass First {\n    @Test fun case() {}\n}\n'
                 'internal class Second {\n    @org.junit.Test fun case() {}\n}\nprivate class Helper {}\n'),
                (zapstore, 'package example;\npublic final class ZapstoreTest {\n    @Test public void case() {}\n}\n'),
                (play, 'package example\nclass PlayTest {\n    @Test fun case() {}\n}\n'),
            ):
                source = root / path
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text(body)
            subprocess.run(['git', 'add', '.'], cwd=root, check=True)
            self.assertEqual({
                'Zapstore': {'another.pkg.First', 'another.pkg.Second', 'example.ZapstoreTest'},
                'Play': {'another.pkg.First', 'another.pkg.Second', 'example.PlayTest'},
            }, changed_jvm_tests(added_entry(common) + added_entry(zapstore) + added_entry(play), root=root))
            self.assertIsNone(changed_jvm_tests(entry(common, new='000000', status='D'), root=root))
            self.assertIsNone(changed_jvm_tests(entry('app/src/test/java/example/Missing.kt'), root=root))

    def test_a_shared_helper_in_a_test_file_requires_full_validation(self):
        """Route exported code beside tests to full CI even when a test remains selectable."""
        test = 'app/src/test/java/example/Tests.kt'
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            source = root / test
            source.parent.mkdir(parents=True)
            standalone = 'package example\nclass First {\n    @Test fun case() {}\n}\n'
            source.write_text(standalone)
            subprocess.run(['git', 'add', test], cwd=root, check=True)
            raw = added_entry(test)
            self.assertEqual({'example.First'}, changed_jvm_tests(raw, root=root)['Play'])
            for helper in ('class SharedHelper {}', '@Suppress("private fun") internal fun sharedHelper() = 0',
                           'internal /* comment */ fun sharedHelper() = 0',
                           'internal val sharedFixture = 0', 'internal object SharedFixture {}'):
                with self.subTest(helper=helper):
                    source.write_text(f'{standalone}{helper}\n')
                    self.assertIsNone(changed_jvm_tests(raw, root=root))

    def test_an_unchanged_consumer_of_a_nested_test_helper_requires_full_validation(self):
        """A selected class can expose fixtures used by other test files."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            source = root / 'app/src/test/java/example/SelectedTest.kt'
            source.parent.mkdir(parents=True)
            source.write_text('package example\nclass SelectedTest {\n'
                              '    internal class Harness\n    @Test fun case() {}\n}\n')
            subprocess.run(['git', 'add', '.'], cwd=root, check=True)
            raw = added_entry(str(source.relative_to(root)))
            self.assertEqual({'example.SelectedTest'}, changed_jvm_tests(raw, root=root)['Play'])
            consumer = source.with_name('ConsumerTest.kt')
            consumer.write_text('package example\nclass ConsumerTest {\n'
                                '    @Test fun case() { SelectedTest.Harness() }\n}\n')
            subprocess.run(['git', 'add', str(consumer)], cwd=root, check=True)
            self.assertIsNone(changed_jvm_tests(raw, root=root))

    def test_removing_a_shared_helper_still_requires_full_validation(self):
        """A caller can silently switch overloads after a shared declaration is removed."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            source = root / 'app/src/test/java/example/SelectedTest.kt'
            source.parent.mkdir(parents=True)
            tests = 'package example\nclass SelectedTest {\n    @Test fun case() {}\n}\n'
            prior_helper = tests + 'internal fun makeFixture() = 1\n'
            old_blob = subprocess.check_output(['git', 'hash-object', '-w', '--stdin'], cwd=root,
                                               input=prior_helper, text=True).strip()
            source.write_text(tests)
            subprocess.run(['git', 'add', '.'], cwd=root, check=True)
            self.assertIsNone(changed_jvm_tests(entry(str(source.relative_to(root)), old_blob=old_blob), root=root))

    def test_selected_jvm_classes_require_a_passing_case_each(self):
        """An absent or skipped class cannot be counted as verified."""
        classes = ['example.Passed', 'example.Enclosed', 'example.Absent', 'example.Skipped']
        outcomes = {'example.Passed#tested': ['passed'], 'example.Enclosed$Inner#tested': ['passed'],
                    'example.Skipped#ignored': ['skipped']}
        self.assertEqual(['example.Absent', 'example.Skipped'], unverified_classes(classes, outcomes))

    def test_develop_mode_can_restore_full_pr_validation_without_changing_master(self):
        ordinary = entry('app/src/main/java/example/Store.kt')
        for override in ('full', 'unknown', 'COMPILE'):
            with self.subTest(override=override):
                self.assertEqual('full', cli_outputs('pull_request', 'merge-queue', [], ordinary,
                                                     branch='develop', develop_mode=override)['ci_mode'])
                self.assertEqual('precheck', cli_outputs('pull_request', 'merge-queue', [], ordinary,
                                                         branch='master', develop_mode=override)['ci_mode'])

    def test_precheck_requires_activation_current_labels_and_known_complete_diff(self):
        ordinary = entry('app/src/main/java/example/Screen.kt')
        self.assertTrue(precheck_mode('pull_request', 'merge-queue', [], ordinary))
        self.assertTrue(precheck_mode('pull_request', 'merge-queue', ['bug'], ordinary))
        for labels in (None, {}, ['ci:full'], ['bug', 'ci:full'], [1]):
            self.assertFalse(precheck_mode('pull_request', 'merge-queue', labels, ordinary))
        for event in ('push', 'merge_group', 'schedule', 'workflow_dispatch', ''):
            self.assertFalse(precheck_mode(event, 'merge-queue', [], ordinary))
        for mode in ('', 'unknown', 'legacy', 'MERGE-QUEUE'):
            self.assertFalse(precheck_mode('pull_request', mode, [], ordinary))
        for raw in (None, b'', b'bad', entry('gradle/libs.versions.toml'),
                    entry('.github/workflows/android-ci.yml'),
                    entry('app/src/main/marmotkit/MARMOT_VERSION'),
                    ordinary + entry('build.gradle.kts'),
                    entry('app/src/main/java/example/Screen.kt', new='120000')):
            self.assertFalse(precheck_mode('pull_request', 'merge-queue', [], raw))

    def test_required_test_metadata_is_not_docs_only_but_can_use_precheck(self):
        """Check that valid test metadata uses precheck and invalid inputs use full CI."""
        source = entry('app/src/main/java/example/Screen.kt')
        for path in ('config/maestro-screen-assertions.json', 'docs/invariant-gates.md',
                     'docs/invariant-gates/ExampleCoverageTest.md',
                     'docs/manual-release-testing-surfaces.json',
                     'docs/manual-release-testing/surfaces/app/src/main/java/example/Screen.kt.json'):
            for raw in (entry(path), source + entry(path)):
                values = cli_outputs('pull_request', 'merge-queue', [], raw)
                self.assertEqual(values['docs_only'], 'false')
                self.assertEqual(values['precheck'], 'true')
                self.assertEqual(values['supplemental_campaigns'], 'false')
            for raw in (entry(path, new='120000'), entry(path, old='100755'),
                        entry(path, status='T'), source + entry('docs/unknown.json')):
                self.assertEqual(validation_mode('pull_request', 'merge-queue', [], raw), 'full')

    def test_isolated_host_suites_use_complete_diff_and_fail_closed(self):
        source = entry('app/src/main/java/example/Screen.kt')
        legacy = cli_outputs('pull_request', '', [], source)
        self.assertEqual(legacy['ci_mode'], 'legacy-pr')
        self.assertEqual(legacy['tooling_regressions'], 'false')
        for event in ('pull_request', 'merge_group', 'push', 'schedule', 'workflow_dispatch'):
            value = cli_outputs(event, 'merge-queue', [], source)['tooling_regressions']
            self.assertEqual(value, str(event != 'pull_request').lower())
        for raw in (None, b'', b'bad', source + entry('scripts/helper.py'),
                    source + entry('tools/attachment-fixture/server.py'),
                    source + entry('.maestro/runtime/example.yaml'),
                    source + entry('app/src/androidTest/java/example/Fixture.kt'),
                    source + entry('build.gradle.kts')):
            self.assertEqual(cli_outputs('pull_request', '', [], raw)['tooling_regressions'], 'true')
        for labels in (None, {}, ['ci:full'], [1]):
            self.assertEqual(cli_outputs('pull_request', '', labels, source)['tooling_regressions'], 'true')

    def test_modes_are_exclusive_and_activated_prs_have_one_lane(self):
        for event in ('pull_request', 'merge_group', 'push', 'workflow_dispatch'):
            for configured in ('merge-queue', '', 'unknown'):
                for labels in (None, {}, [], ['ci:full'], ['bug'], [1], 'ci:full'):
                    for raw in (None, b'', entry('gradle.properties'), entry('app/src/main/java/example/Screen.kt')):
                        selected = validation_selection(event, configured, labels, raw)
                        mode = selected['ci_mode']
                        count = sum(selected[key] == 'true' for key in ('precheck', 'full_matrix'))
                        self.assertLessEqual(count, 1)
                        self.assertEqual(mode, validation_mode(event, configured, labels, raw))
                        self.assertIn(mode, ('full', 'precheck', 'legacy-pr'))
                        if event == 'pull_request' and configured == 'merge-queue':
                            self.assertEqual(count, 1)
                            self.assertIn(mode, ('full', 'precheck'))
                        if event != 'pull_request':
                            self.assertEqual(mode, 'full')
                        self.assertEqual(precheck_mode(event, configured, labels, raw), mode == 'precheck')

    def test_cli_core_and_supplemental_selection_are_independent(self):
        ordinary = entry('app/src/main/java/example/Screen.kt')
        for event, mode, labels, raw, full, campaigns in [
            ('pull_request', 'merge-queue', [], ordinary, 'false', 'false'),
            ('pull_request', 'merge-queue', ['ci:full'], ordinary, 'true', 'false'),
            ('pull_request', 'merge-queue', None, ordinary, 'true', 'false'),
            ('merge_group', '', [], ordinary, 'true', 'false'),
            ('merge_group', '', [], entry('README.md'), 'true', 'false'),
            ('merge_group', '', [], entry('gradle.properties'), 'true', 'true'),
            ('workflow_dispatch', '', [], None, 'true', 'true'),
        ]:
            with self.subTest(event=event, labels=labels, raw=raw):
                values = cli_outputs(event, mode, labels, raw)
                self.assertEqual(values['full_matrix'], full)
                self.assertEqual(values['supplemental_campaigns'], campaigns)
                if full == 'true':
                    self.assertEqual(values['docs_only'], 'false')

    def test_cli_github_output_matches_stdout_and_observes_diff_once(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / 'output'
            stdout = io.StringIO()
            with patch.dict(os.environ, {'GITHUB_OUTPUT': str(output)}, clear=True), \
                 contextlib.redirect_stdout(stdout), \
                 patch('sys.argv', ['classifier', '--event', 'merge_group', '--head', 'b' * 40]), \
                 patch('scripts.check_ci_changes.complete_diff', return_value=entry('README.md')) as diff:
                main()
            diff.assert_called_once_with('merge_group', '', 'b' * 40)
            self.assertEqual(output.read_text(), stdout.getvalue())
            self.assertEqual(set(dict(line.split('=', 1) for line in stdout.getvalue().splitlines())),
                             {'ci_mode', 'precheck', 'full_matrix', 'docs_only', 'supplemental_campaigns',
                              'tooling_regressions', 'pr_base', 'proof_base'})

    def test_cli_uses_verified_merge_checkout_when_event_base_is_stale(self):
        """A stale event base cannot change the diff or proof key for the tested merge."""
        stale, base, head, merged = (c * 40 for c in 'abcd')
        parents = subprocess.CompletedProcess([], 0, f'{merged} {base} {head}')
        diff = subprocess.CompletedProcess([], 0, entry('README.md'))
        with patch('scripts.check_ci_changes.subprocess.run', side_effect=[parents, diff]) as run:
            outputs = cli_outputs('pull_request', base=stale, head=head, observe=True)
        self.assertEqual(outputs['pr_base'], base)
        self.assertEqual(outputs['proof_base'], base)
        self.assertEqual(outputs['docs_only'], 'true')
        self.assertEqual(run.call_args.args[0][-1], f'{base}...{merged}')

    def test_cli_declines_a_checkout_that_does_not_merge_the_event_head(self):
        """A mismatched head or single-parent checkout cannot qualify for CI shortcuts."""
        base, head, merged, other_head = (c * 40 for c in 'abcd')
        for commits in (f'{merged} {base} {other_head}', f'{merged} {base}'):
            with self.subTest(commits=commits):
                parents = subprocess.CompletedProcess([], 0, commits)
                with patch('scripts.check_ci_changes.subprocess.run', return_value=parents) as run:
                    outputs = cli_outputs('pull_request', mode='merge-queue', base=base,
                                          head=head, observe=True)
                self.assertEqual(outputs['pr_base'], '')
                self.assertEqual(outputs['proof_base'], '')
                self.assertEqual(outputs['docs_only'], 'false')
                self.assertEqual(outputs['ci_mode'], 'full')
                self.assertEqual(run.call_count, 1)

    def test_failed_pr_diff_keeps_the_base_for_tooling_but_disallows_proofs(self):
        """A failed diff preserves the base for validators and disables proof reuse."""
        base, head, merged = (c * 40 for c in 'abc')
        parents = subprocess.CompletedProcess([], 0, f'{merged} {base} {head}')
        error = subprocess.CalledProcessError(1, 'git diff')
        with patch('scripts.check_ci_changes.subprocess.run', side_effect=[parents, error]):
            outputs = cli_outputs('pull_request', mode='merge-queue', head=head, observe=True)
        self.assertEqual(outputs['pr_base'], base)
        self.assertEqual(outputs['proof_base'], '')
        self.assertEqual(outputs['ci_mode'], 'full')

    def test_only_known_plain_prose_files_skip_android(self):
        self.assertTrue(docs_only_diff(entry('README.md') + entry('docs/ci.md')))
        for path in ['app/src/main/assets/help.md', 'scripts/README.md',
                     'docs/manual-release-testing-surfaces.json',
                     'docs/composer-dictation-device-matrix.md', '.github/workflows/ci.yml',
                     'gradle.properties', 'new-unclassified-file.md', '../README.md']:
            with self.subTest(path=path):
                self.assertFalse(docs_only_diff(entry('README.md') + entry(path)))

    def test_registry_only_changes_run_the_invariant_validator(self):
        """Registry edits cannot skip their Kotlin validator or its test-input campaigns."""
        for status, old, new in [('A', '000000', '100644'), ('M', '100644', '100644'),
                                 ('D', '100644', '000000')]:
            for path in ('docs/invariant-gates.md', 'docs/invariant-gates/ExampleCoverageTest.md'):
                with self.subTest(status=status, path=path):
                    raw = entry(path, old=old, new=new, status=status)
                    self.assertFalse(docs_only_diff(raw))
                    self.assertFalse(supplemental_campaigns_diff(raw))
                    self.assertFalse(docs_only_diff(entry('README.md') + raw))
        invalid = entry('docs/invariant-gates/nested/ExampleCoverageTest.md')
        self.assertFalse(docs_only_diff(invalid))
        self.assertTrue(supplemental_campaigns_diff(invalid))

    def test_renamed_or_deleted_code_cannot_be_hidden_as_docs(self):
        self.assertFalse(docs_only_diff(
            entry('app/src/main/Source.kt', new='000000', status='D') +
            entry('docs/Source.md', old='000000', status='A')))

    def test_symlinks_executables_and_unknown_status_are_full(self):
        for raw in [entry('README.md', new='120000'), entry('README.md', old='100755'),
                    entry('docs/README.md', status='T'), b'', b'broken\0',
                    entry('README.md')[:-1]]:
            self.assertFalse(docs_only_diff(raw))

    def test_push_dispatch_and_missing_refs_are_full_without_git(self):
        with patch('scripts.check_ci_changes.subprocess.run') as run:
            for event in ['workflow_dispatch', 'unknown']:
                self.assertFalse(classify(event, 'a' * 40, 'b' * 40))
            self.assertFalse(classify('pull_request', '', 'b' * 40))
            self.assertFalse(classify('pull_request', '--bad-ref', 'b' * 40))
            run.assert_not_called()

    def test_unavailable_diff_is_full(self):
        with patch('scripts.check_ci_changes.subprocess.run',
                   side_effect=subprocess.CalledProcessError(1, 'git')):
            self.assertFalse(classify('pull_request', 'a' * 40, 'b' * 40))

    def test_actual_git_diff_keeps_earlier_code_after_a_docs_fixup(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            def git(*args):
                return subprocess.check_output(['git', '-C', directory, *args], text=True).strip()
            git('init', '-q')
            git('config', 'user.name', 'Fixture')
            git('config', 'user.email', 'fixture@example.invalid')
            git('config', 'commit.gpgsign', 'false')
            (root / 'README.md').write_text('base\n')
            git('add', '.')
            git('commit', '-qm', 'base')
            base = git('rev-parse', 'HEAD')
            (root / 'README.md').write_text('prose\n')
            git('commit', '-qam', 'docs')
            head = git('rev-parse', 'HEAD')
            raw = subprocess.check_output(['git', '-C', directory, 'diff', '--raw',
                                           '--no-abbrev', '--no-renames', '-z', f'{base}...{head}'])
            self.assertTrue(docs_only_diff(raw))
            (root / 'Source.kt').write_text('code\n')
            git('add', '.')
            git('commit', '-qm', 'code')
            (root / 'README.md').write_text('docs fixup\n')
            git('commit', '-qam', 'docs fixup')
            raw = subprocess.check_output(['git', '-C', directory, 'diff', '--raw',
                                           '--no-abbrev', '--no-renames', '-z', f'{base}...HEAD'])
            self.assertFalse(docs_only_diff(raw))


class MergeGroupDiffTest(unittest.TestCase):
    def test_queue_diff_requires_ancestor_and_uses_complete_integration(self):
        with patch('scripts.check_ci_changes.subprocess.run',
                   return_value=subprocess.CompletedProcess([], 0, entry('README.md'))) as run:
            self.assertEqual(complete_diff('merge_group', 'a' * 40, 'b' * 40), entry('README.md'))
            self.assertEqual(run.call_args_list[0].args[0],
                             ['git', 'merge-base', '--is-ancestor', 'a' * 40, 'b' * 40])
            self.assertEqual(run.call_args_list[1].args[0][-1], 'a' * 40 + '..' + 'b' * 40)

    def test_missing_objects_nonancestor_or_timeout_never_skip_validation(self):
        for error in [OSError('missing git'), subprocess.CalledProcessError(1, 'git'),
                      subprocess.TimeoutExpired('git', 30)]:
            with self.subTest(error=error), patch('scripts.check_ci_changes.subprocess.run',
                                                 side_effect=error):
                self.assertFalse(classify('merge_group', 'a' * 40, 'b' * 40))
                self.assertTrue(supplemental_campaigns('merge_group', 'a' * 40, 'b' * 40))
        with patch('scripts.check_ci_changes.subprocess.run') as run:
            for base, head in [('', 'b' * 40), ('a' * 40, ''), ('bad', 'b' * 40)]:
                self.assertIsNone(complete_diff('merge_group', base, head))
            run.assert_not_called()

    def test_docs_fixup_does_not_hide_earlier_queue_code(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            def git(*args):
                return subprocess.check_output(['git', '-C', directory, *args], text=True).strip()
            git('init', '-q')
            git('config', 'user.name', 'Fixture')
            git('config', 'user.email', 'fixture@example.invalid')
            git('config', 'commit.gpgsign', 'false')
            (root / 'README.md').write_text('base\n')
            git('add', '.')
            git('commit', '-qm', 'base')
            base = git('rev-parse', 'HEAD')
            (root / 'Source.kt').write_text('code\n')
            git('add', '.')
            git('commit', '-qm', 'code')
            (root / 'README.md').write_text('docs fixup\n')
            git('commit', '-qam', 'docs fixup')
            head = git('rev-parse', 'HEAD')
            original = subprocess.run
            def in_fixture(args, **kw):
                return original(['git', '-C', directory, *args[1:]], **kw)
            with patch('scripts.check_ci_changes.subprocess.run', side_effect=in_fixture):
                self.assertFalse(classify('merge_group', base, head))
                self.assertTrue(supplemental_campaigns('merge_group', base, head))

    def test_ordinary_queue_diff_retains_existing_campaign_selection(self):
        for path, docs, campaigns in [('README.md', True, False),
                                      ('app/src/main/java/org/example/Screen.kt', False, False),
                                      ('.github/workflows/android-ci.yml', False, True)]:
            with self.subTest(path=path), patch('scripts.check_ci_changes.subprocess.run',
                    return_value=subprocess.CompletedProcess([], 0, entry(path))):
                self.assertFalse(classify('merge_group', 'a' * 40, 'b' * 40))
                self.assertEqual(supplemental_campaigns('merge_group', 'a' * 40, 'b' * 40), campaigns)


class SupplementalCampaignTest(unittest.TestCase):
    def test_ordinary_changes_defer_only_supplemental_campaigns(self):
        ordinary = ['README.md', 'docs/ci.md', 'app/src/main/java/org/example/Screen.kt',
                    'app/src/test/java/org/example/ScreenTest.kt',
                    'app/src/play/java/org/example/Push.java',
                    'app/src/main/res/values/strings.xml', 'app/src/test/snapshots/screen.png']
        for path in ordinary:
            with self.subTest(path=path):
                self.assertFalse(supplemental_campaigns_diff(entry(path)))
        self.assertFalse(supplemental_campaigns_diff(b''.join(entry(p) for p in ordinary)))
        for status, old, new in [('A', '000000', '100644'), ('D', '100644', '000000')]:
            self.assertFalse(supplemental_campaigns_diff(entry(ordinary[2], old, new, status)))

    def test_detekt_baseline_is_ordinary_but_its_rules_stay_full(self):
        """Only the detekt baseline, which every lane already enforces, may use the PR precheck."""
        baseline = 'config/detekt/detekt-baseline.xml'
        self.assertFalse(supplemental_campaigns_diff(entry(baseline)))
        self.assertFalse(supplemental_campaigns_diff(
            entry('app/src/main/java/org/example/Screen.kt') + entry(baseline)))
        for path in ('config/detekt/detekt.yml', 'config/detekt/other.xml', baseline + '/extra'):
            with self.subTest(path=path):
                self.assertTrue(supplemental_campaigns_diff(entry(path)))
        self.assertTrue(supplemental_campaigns_diff(entry(baseline, old='100755', new='100755')))
        self.assertTrue(supplemental_campaigns_diff(entry(baseline) + entry('config/detekt/detekt.yml')))
        self.assertEqual('precheck', cli_outputs('pull_request', 'merge-queue', [], entry(baseline))['ci_mode'])
        for event in ('merge_group', 'push'):
            self.assertEqual('full', cli_outputs(event, 'merge-queue', [], entry(baseline))['ci_mode'])

    def test_build_security_packaging_and_unknown_inputs_run_campaigns(self):
        full = ['app/build.gradle.kts', 'gradle/libs.versions.toml', 'gradlew',
                '.github/workflows/android-ci.yml', 'scripts/check_ci_changes.py',
                'app/src/main/AndroidManifest.xml', 'app/src/main/assets/help.md', 'app/src/main/assets/java/Hidden.kt',
                'app/src/main/marmotkit/MARMOT_VERSION', 'app/src/main/jniLibs/lib.so',
                'docs/composer-dictation-device-matrix.md', 'unknown.md',
                '../README.md', 'app/src/main/java/../Hidden.kt',
                'app/src/main/java/./Hidden.kt', 'app/src/main/java//Hidden.kt',
                '/README.md', 'docs/evil\\name.md', 'docs/evil\nname.md']
        for path in full:
            with self.subTest(path=path):
                self.assertTrue(supplemental_campaigns_diff(entry('README.md') + entry(path)))

    def test_missing_malformed_or_unsafe_diff_is_full(self):
        for raw in [b'', b'broken\0', entry('README.md')[:-1],
                    entry('README.md', new='120000'), entry('README.md', old='100755'),
                    entry('README.md', status='R100'), entry('README.md', status='D'),
                    entry('README.md').replace(b'a' * 40, b'invalid'),
                    entry('README.md').replace(b'README.md', b'\xff')]:
            with self.subTest(raw=raw):
                self.assertTrue(supplemental_campaigns_diff(raw))

    def test_nightly_manual_tags_or_unavailable_evidence_run_full(self):
        with patch('scripts.check_ci_changes.subprocess.run') as run:
            for event in ['schedule', 'workflow_dispatch', 'unknown']:
                self.assertTrue(supplemental_campaigns(event, 'a' * 40, 'b' * 40))
            for event, base in [('pull_request', ''), ('push', 'bad'), ('push', '0' * 40)]:
                if base == '0' * 40:
                    run.side_effect = subprocess.CalledProcessError(1, 'git')
                self.assertTrue(supplemental_campaigns(event, base, 'b' * 40))
        with patch('scripts.check_ci_changes.subprocess.run',
                   return_value=subprocess.CompletedProcess([], 0, entry('README.md'))):
            self.assertFalse(supplemental_campaigns('pull_request', 'a' * 40, 'b' * 40))
            self.assertFalse(supplemental_campaigns('push', 'a' * 40, 'b' * 40))
        for error in [OSError('unavailable'), subprocess.TimeoutExpired('git', 30)]:
            with patch('scripts.check_ci_changes.subprocess.run', side_effect=error):
                self.assertTrue(supplemental_campaigns('pull_request', 'a' * 40, 'b' * 40))


if __name__ == '__main__':
    unittest.main()
