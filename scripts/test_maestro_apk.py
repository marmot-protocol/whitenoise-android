"""Reject wrong-source APKs and ensure the optional pilot cannot replace normal CI."""

from datetime import datetime, timedelta, timezone
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import re
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import zipfile

from scripts import maestro_apk as pilot


ROOT = Path(__file__).resolve().parents[1]
SOURCE = 'a' * 40


def producer():
    """Return successful internal CI metadata with a fixed source and attempt."""
    return {'id': 123, 'run_attempt': 1, 'head_sha': SOURCE, 'head_branch': 'feature',
            'repository': {'full_name': pilot.REPOSITORY}, 'head_repository': {'full_name': pilot.REPOSITORY},
            'path': pilot.WORKFLOW, 'event': 'pull_request', 'status': 'completed', 'conclusion': 'success'}


def artifact():
    """Return matching, unexpired artifact metadata without network access."""
    return {'id': 456, 'expired': False, 'size_in_bytes': 100,
            'expires_at': (datetime.now(timezone.utc) + timedelta(days=1)).isoformat(),
            'digest': 'sha256:' + 'b' * 64, 'workflow_run': {'id': 123, 'head_sha': SOURCE},
            'name': f'maestro-dev-apk-{SOURCE}-123-1'}


class MaestroArtifactTest(unittest.TestCase):
    def test_exact_successful_internal_producer(self):
        """Admit a matching artifact from a successful internal producer."""
        pilot.validate_metadata(artifact(), producer(), '456', SOURCE)

    def test_wrong_provenance_is_rejected(self):
        """Reject wrong source, producer, attempt, expiry and malformed API fields."""
        for key, value in [('head_sha', 'c' * 40), ('path', '.github/workflows/other.yml'),
                           ('conclusion', 'failure'), ('status', 'in_progress'), ('event', 'workflow_dispatch'),
                           ('head_repository', {'full_name': 'someone/fork'}), ('run_attempt', 2),
                           ('repository', None), ('head_repository', None)]:
            with self.subTest(field=key):
                run = producer()
                run[key] = value
                with self.assertRaises(ValueError):
                    pilot.validate_metadata(artifact(), run, '456', SOURCE)
        for key, value in [('expired', True), ('expires_at', '2020-01-01T00:00:00+00:00'),
                           ('expires_at', '2099-01-01T00:00:00'),
                           ('digest', ''), ('digest', None), ('digest', 123), ('expires_at', None),
                           ('id', 457), ('size_in_bytes', pilot.MAX_APK_BYTES * 2),
                           ('workflow_run', None), ('workflow_run', {'id': 999, 'head_sha': SOURCE}),
                           ('name', 'unrelated-apk')]:
            with self.subTest(field=key):
                selected = artifact()
                selected[key] = value
                with self.assertRaises(ValueError):
                    pilot.validate_metadata(selected, producer(), '456', SOURCE)

    def test_untrusted_inputs_are_not_shell_commands(self):
        """Reject malformed dispatch inputs before they can reach subprocess calls."""
        pilot.validate_inputs('456', SOURCE, '20')
        for values in [('', SOURCE, '1'), ('456;echo bad', SOURCE, '1'), ('456', 'main', '1'),
                       ('456', SOURCE, '0'), ('456', SOURCE, '21'), ('456', SOURCE, '1\n2')]:
            with self.subTest(values=values), self.assertRaises(ValueError):
                pilot.validate_inputs(*values)

    def make_archive(self, directory, *, arm64=False, manifest_changes=None, extra=None):
        """Write a tiny APK and manifest ZIP fixture with optional contract violations."""
        apk = directory / 'fixture.apk'
        elf = b'\x7fELF\x02\x01' + bytes(12) + b'\x3e\x00'
        with zipfile.ZipFile(apk, 'w') as zipped:
            zipped.writestr('lib/arm64-v8a/libmarmot_uniffi.so' if arm64 else pilot.NATIVE_LIBRARY, elf)
        manifest = {'schema': 1, 'repository': pilot.REPOSITORY, 'workflow': pilot.WORKFLOW,
                    'source_sha': SOURCE, 'checkout_sha': 'd' * 40, 'run_id': 123, 'run_attempt': 1,
                    'application_id': pilot.PACKAGE, 'variant': 'devZapstoreBenchmarkRelease',
                    'apk_sha256': pilot.sha256(apk)}
        manifest.update(manifest_changes or {})
        archive = directory / 'artifact.zip'
        with zipfile.ZipFile(archive, 'w') as zipped:
            zipped.write(apk, 'app.apk')
            zipped.writestr('provenance.json', json.dumps(manifest))
            if extra:
                zipped.writestr(extra, b'bad')
        selected = artifact()
        selected['digest'] = 'sha256:' + pilot.sha256(archive)
        return archive, selected

    def test_archive_integrity_and_native_architecture(self):
        """Admit only flat archives with matching provenance and the x86_64 runtime."""
        for changes in [{}, {'arm64': True}, {'extra': '../escape'},
                        {'manifest_changes': {'source_sha': 'e' * 40}},
                        {'manifest_changes': {'checkout_sha': None}},
                        {'manifest_changes': {'apk_sha256': 'f' * 64}}]:
            with self.subTest(changes=changes), tempfile.TemporaryDirectory() as temporary:
                directory = Path(temporary)
                archive, selected = self.make_archive(directory, **changes)
                if not changes:
                    result = pilot.extract_verified(archive, directory / 'out', selected, producer(), SOURCE)
                    self.assertEqual(result['source_sha'], SOURCE)
                else:
                    with self.assertRaises(ValueError):
                        pilot.extract_verified(archive, directory / 'out', selected, producer(), SOURCE)

    def test_api_digest_is_checked_before_extraction(self):
        """Reject an archive digest mismatch without creating output files."""
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            archive, selected = self.make_archive(directory)
            selected['digest'] = 'sha256:' + '0' * 64
            with self.assertRaisesRegex(ValueError, 'archive digest'):
                pilot.extract_verified(archive, directory / 'out', selected, producer(), SOURCE)
            self.assertFalse((directory / 'out').exists())


    def test_stage_records_existing_apk_without_a_build(self):
        """Verify retained APK bytes and producer provenance without invoking a build."""
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            self.make_archive(directory)
            with mock.patch.dict(os.environ, {'APK_SOURCE_SHA': SOURCE, 'GITHUB_RUN_ID': '123',
                                              'GITHUB_RUN_ATTEMPT': '1'}), \
                    mock.patch.object(pilot.subprocess, 'check_output', return_value='d' * 40 + '\n') as git:
                pilot.stage(directory / 'fixture.apk', directory / 'stage')
            git.assert_called_once_with(['git', 'rev-parse', 'HEAD'], text=True)
            manifest = json.loads((directory / 'stage/provenance.json').read_text())
            self.assertEqual(manifest['source_sha'], SOURCE)
            self.assertEqual(manifest['checkout_sha'], 'd' * 40)
            self.assertEqual((manifest['run_id'], manifest['run_attempt']), (123, 1))
            self.assertEqual(manifest['apk_sha256'], pilot.sha256(directory / 'stage/app.apk'))
            self.assertEqual((directory / 'stage/app.apk').read_bytes(), (directory / 'fixture.apk').read_bytes())

    def test_fetch_records_identity_and_rejects_wrong_archive_size(self):
        """Admit verified APKs without querying unrelated CI, rejecting incorrect size."""
        for wrong_size in (False, True):
            with self.subTest(wrong_size=wrong_size), tempfile.TemporaryDirectory() as temporary:
                directory = Path(temporary)
                archive, selected = self.make_archive(directory)
                selected['size_in_bytes'] = archive.stat().st_size + int(wrong_size)
                destination = directory / 'reports/apk'
                def download(command, *, stdout, check, timeout):
                    """Supply fixture bytes while checking the bounded, fixed-repository download."""
                    self.assertEqual(command, ['gh', 'api', f'repos/{pilot.REPOSITORY}/actions/artifacts/456/zip'])
                    self.assertTrue(check)
                    self.assertEqual(timeout, 120)
                    stdout.write(archive.read_bytes())
                with mock.patch.dict(os.environ, {'GITHUB_SHA': 'e' * 40, 'GITHUB_RUN_ID': '999'}), \
                        mock.patch.object(pilot, 'api', side_effect=[selected, producer()]) as metadata, \
                        mock.patch.object(pilot.subprocess, 'run', side_effect=download):
                    if wrong_size:
                        with self.assertRaisesRegex(ValueError, 'archive size'):
                            pilot.fetch('456', SOURCE, '20', destination)
                        self.assertFalse(destination.exists())
                    else:
                        pilot.fetch('456', SOURCE, '20', destination)
                        evidence = json.loads((destination.parent / 'selection.json').read_text())
                        self.assertEqual(evidence['producer']['source_sha'], SOURCE)
                        self.assertEqual(evidence['artifact_digest'], selected['digest'])
                        self.assertEqual(evidence['pilot_sha'], 'e' * 40)
                        self.assertEqual(evidence['repetitions'], 20)
                    self.assertEqual(metadata.call_args_list, [
                        mock.call('actions/artifacts/456'), mock.call('actions/runs/123')])


class MaestroLocaleTest(unittest.TestCase):
    def test_persisted_and_fresh_image_properties_follow_android_order(self):
        """Verify persisted, legacy and product-property locale precedence."""
        cases = [({'persist.sys.locale': 'en-US'}, 'en-US'),
                 ({'ro.product.locale': 'en-US'}, 'en-US'),
                 ({'persist.sys.locale': 'null', 'ro.product.locale': 'en-US'}, 'en-US'),
                 ({'persist.sys.locale': 'fr-FR', 'ro.product.locale': 'en-US'}, 'fr-FR'),
                 ({'persist.sys.language': 'fr', 'persist.sys.country': 'CA',
                   'ro.product.locale': 'en-US'}, 'fr-CA'),
                 ({'ro.product.locale.language': 'en', 'ro.product.locale.region': 'US'}, 'en-US')]
        for properties, expected in cases:
            with self.subTest(properties=properties), mock.patch.dict(os.environ, {'GITHUB_ACTIONS': 'true'}):
                def getprop(command, *, text, timeout):
                    """Serve fixture properties while checking the bounded emulator-only probe."""
                    self.assertEqual(command[:5], ['adb', '-s', 'emulator-5554', 'shell', 'getprop'])
                    self.assertTrue(text)
                    self.assertEqual(timeout, 10)
                    return properties.get(command[-1], '') + '\r\n'
                with mock.patch.object(pilot.subprocess, 'check_output', side_effect=getprop):
                    self.assertEqual(pilot.device_locale(), expected)

    def test_unknown_locale_and_non_ci_device_probe_fail_closed(self):
        """Reject unknown locales and prevent non-CI device commands."""
        with mock.patch.dict(os.environ, {'GITHUB_ACTIONS': 'true'}), \
                mock.patch.object(pilot.subprocess, 'check_output', return_value='null\n'):
            with self.assertRaisesRegex(ValueError, 'Cannot determine'):
                pilot.device_locale()
        with mock.patch.dict(os.environ, {'GITHUB_ACTIONS': 'false'}), \
                mock.patch.object(pilot.subprocess, 'check_output') as adb:
            with self.assertRaisesRegex(ValueError, 'disposable'):
                pilot.device_locale()
            adb.assert_not_called()


class MaestroOfflineTest(unittest.TestCase):
    def test_disconnect_is_observed_before_admitting_the_emulator(self):
        """Wait for disconnection and retain the successful network-state evidence."""
        dumps = iter(['Active default network: 100\n', 'Active default network: none\n'])
        commands = []
        def adb(command, *, text, timeout):
            """Model a default network disappearing after airplane mode is applied."""
            self.assertEqual(command[:4], ['adb', '-s', 'emulator-5554', 'shell'])
            self.assertTrue(text)
            self.assertEqual(timeout, 5)
            args = tuple(command[4:])
            commands.append(args)
            if args == ('cmd', 'connectivity', 'airplane-mode'):
                return 'enabled\r\n'
            if args == ('dumpsys', 'connectivity'):
                return next(dumps)
            return ''
        output = io.StringIO()
        with mock.patch.dict(os.environ, {'GITHUB_ACTIONS': 'true'}), \
                mock.patch.object(pilot.subprocess, 'check_output', side_effect=adb), \
                mock.patch.object(pilot.time, 'sleep') as settle, redirect_stdout(output):
            pilot.offline()
        self.assertEqual(commands[:4], [('cmd', 'connectivity', 'airplane-mode', 'enable'),
                                       ('svc', 'wifi', 'disable'), ('svc', 'data', 'disable'),
                                       ('cmd', 'connectivity', 'airplane-mode')])
        settle.assert_called_once_with(1)
        self.assertIn('airplane_mode=enabled', output.getvalue())
        self.assertIn('Active default network: none', output.getvalue())

    def test_slow_radio_teardown_is_observed_without_admitting_a_connected_emulator(self):
        """Regress the hosted cellular network still present after the old four-second window."""
        dumps = iter(['Active default network: 101\n'] * 7 + ['Active default network: none\n'])
        def adb(command, **kwargs):
            """Return only the late actual disconnection as a successful admission."""
            if command[-1] == 'airplane-mode':
                return 'enabled'
            return next(dumps) if command[-1] == 'connectivity' else ''
        with mock.patch.dict(os.environ, {'GITHUB_ACTIONS': 'true'}), \
                mock.patch.object(pilot.subprocess, 'check_output', side_effect=adb), \
                mock.patch.object(pilot.time, 'sleep') as settle, redirect_stdout(io.StringIO()):
            pilot.offline()
        self.assertEqual(settle.call_count, 7)

    def test_remaining_or_unknown_network_and_disabled_airplane_mode_are_rejected(self):
        """Fail closed on connected, unknown and unapplied airplane-mode states."""
        for state, dump in [('disabled', ''), ('enabled', 'Active default network: 100\n'),
                            ('enabled', 'unexpected dump format\n')]:
            with self.subTest(state=state, dump=dump):
                def adb(command, **kwargs):
                    """Return the chosen failure state without real device commands."""
                    return state if command[-1] == 'airplane-mode' else dump
                with mock.patch.dict(os.environ, {'GITHUB_ACTIONS': 'true'}), \
                        mock.patch.object(pilot.subprocess, 'check_output', side_effect=adb), \
                        mock.patch.object(pilot.time, 'sleep') as settle, redirect_stdout(io.StringIO()):
                    with self.assertRaises(ValueError):
                        pilot.offline()
                self.assertLessEqual(settle.call_count, 19)
        with mock.patch.dict(os.environ, {'GITHUB_ACTIONS': 'false'}), \
                mock.patch.object(pilot.subprocess, 'check_output') as adb:
            with self.assertRaisesRegex(ValueError, 'disposable'):
                pilot.offline()
            adb.assert_not_called()


class MaestroWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        """Read the checked-in workflow once for job-admission contract checks."""
        cls.workflow = (ROOT / '.github/workflows/android-instrumented.yml').read_text()

    def job(self, name):
        """Extract one known job block from the checked-in workflow fixture."""
        text = self.workflow.split(f'\n  {name}:\n', 1)[1]
        return re.split(r'\n  [a-z][a-z-]*:\n', text, maxsplit=1)[0]

    def enabled(self, name, event, selected, responsiveness=False, media_sandbox=False, outbound_share=False,
                mdk_adoption=False, startup_trace=False, mdk_qualification=False, mdk_preview_qualification=False,
                range_selection=False, trace_target='healthy', media_api='30',
                review_demo=False, document_matrix=False):
        """Evaluate the trusted job condition with restricted event/input fixtures.

        Lane narrowing is tested in test_select_instrumented_lanes.py; here the
        selector reports both emulator lanes as affected.
        """
        expression = re.search(r'^    if: (.+)$', self.job(name), re.MULTILINE).group(1)
        if expression.startswith('${{') and expression.endswith('}}'):
            expression = expression[3:-2].strip()
        expression = expression.replace('&&', ' and ').replace('||', ' or ').replace('!inputs.', 'not inputs.').replace('!startsWith', 'not startsWith')
        lanes = SimpleNamespace(outputs=SimpleNamespace(attachment_fixture='true', connected='true'))
        context = {'github': SimpleNamespace(event_name=event),
                     'inputs': SimpleNamespace(physical_fixture_sha='', maestro_pilot=selected, maestro_suite='onboarding',
                         media_trace_target=trace_target, media_sandbox_api=media_api,
                         review_demo_e2e=review_demo, document_provider_matrix=document_matrix,
                         responsiveness_only=responsiveness, media_sandbox_only=media_sandbox,
                         outbound_share_only=outbound_share, mdk_adoption_only=mdk_adoption,
                         media_startup_trace=startup_trace, range_selection_only=range_selection, mdk_qualification=mdk_qualification,
                          mdk_preview_qualification=mdk_preview_qualification),
                     'needs': SimpleNamespace(changes=lanes),
                     'startsWith': lambda value, prefix: value.startswith(prefix),
                     'always': lambda: True, 'cancelled': lambda: False}
        validation = re.search(r'^          TRACE_MODE_VALID: (.+)$', self.job('changes'), re.MULTILINE).group(1)
        validation = validation.removeprefix('${{').removesuffix('}}')
        validation = re.sub(r'!(?!=)', 'not ', validation.replace('&&', ' and ').replace('||', ' or ')).strip()
        lanes.outputs.media_trace_allowed = 'true' if eval(validation, {'__builtins__': {}}, context) else ''
        context['runtime_build_result'] = 'success'
        expression = expression.replace('needs.maestro-runtime-build.result', 'runtime_build_result')
        return eval(expression.replace('!cancelled()', 'not cancelled()'), {'__builtins__': {}}, context)

    def test_startup_trace_cannot_mix_with_mdk_campaigns(self):
        for name in ('mdk-qualification', 'mdk-signed-preview'):
            job = self.job(name)
            reject = job.split('      - name: Reject mixed campaigns\n', 1)[1].split('      - name:', 1)[0]
            self.assertIn('if: inputs.media_startup_trace || ', reject)
            self.assertIn('run: exit 2', reject)
        for name in ('instrumented', 'attachment-fixture', 'maestro-pilot', 'maestro-runtime-build'):
            self.assertFalse(self.enabled(name, 'workflow_dispatch', False, startup_trace=True,
                                          mdk_qualification=True))
            self.assertFalse(self.enabled(name, 'workflow_dispatch', False, startup_trace=True,
                                          mdk_preview_qualification=True))

    def test_range_selection_excludes_unrelated_campaigns(self):
        """A held-pointer dispatch admits one connected lane without the other emulator campaigns."""
        for selected in (False, True):
            self.assertTrue(self.enabled('instrumented', 'workflow_dispatch', selected, range_selection=True))
            for name in ('attachment-fixture', 'maestro-pilot', 'mdk-qualification', 'mdk-signed-preview'):
                self.assertFalse(self.enabled(name, 'workflow_dispatch', selected, range_selection=True))
        self.assertIn("inputs.range_selection_only && 'range-selection'", self.workflow)
        instrumented = self.job('instrumented')
        self.assertIn('inputs.range_selection_only && inputs.range_selection_api ||', instrumented)
        self.assertIn("inputs.range_selection_only && inputs.range_selection_api == '37.0'", instrumented)
        self.assertIn('./scripts/stabilize-android17-emulator.sh', instrumented)

    def test_mdk_qualification_excludes_ordinary_instrumentation(self):
        """The opt-in upgrade runner must not race another test job over its fixture or run unrelated suites."""
        for name in ('instrumented', 'attachment-fixture'):
            self.assertFalse(self.enabled(name, 'workflow_dispatch', False, mdk_qualification=True))
        self.assertIn("inputs.mdk_qualification && 'mdk-qualification'", self.workflow)
        self.assertTrue(self.enabled('mdk-qualification', 'workflow_dispatch', False, mdk_qualification=True))
        self.assertFalse(self.enabled('mdk-qualification', 'pull_request', False, mdk_qualification=True))

    def test_signed_preview_selection_excludes_other_campaigns(self):
        """Only the signed-preview job admits its selection, including mixed inputs that it must reject."""
        for selected in (False, True):
            for native in (False, True):
                for name in ('instrumented', 'attachment-fixture', 'maestro-pilot', 'mdk-qualification'):
                    self.assertFalse(self.enabled(name, 'workflow_dispatch', selected,
                                                  mdk_qualification=native, mdk_preview_qualification=True))
                self.assertTrue(self.enabled('mdk-signed-preview', 'workflow_dispatch', selected,
                                             mdk_qualification=native, mdk_preview_qualification=True))
        for event in ('push', 'pull_request'):
            self.assertFalse(self.enabled('mdk-signed-preview', event, False, mdk_preview_qualification=True))
        self.assertFalse(self.enabled('mdk-signed-preview', 'workflow_dispatch', False))
        self.assertIn("inputs.mdk_preview_qualification && 'mdk-signed-preview'", self.workflow)
        self.assertIn('inputs.mdk_qualification || inputs.mdk_adoption_only || inputs.maestro_pilot',
                      self.job('mdk-signed-preview'))

    def test_pilot_and_normal_jobs_are_exclusive_for_every_event(self):
        """Ensure only a selected manual pilot skips the normal instrumented jobs."""
        for event in ['push', 'pull_request', 'workflow_dispatch']:
            for selected in [True, False]:
                with self.subTest(event=event, selected=selected):
                    pilot_enabled = event == 'workflow_dispatch' and selected
                    self.assertEqual(self.enabled('maestro-pilot', event, selected), pilot_enabled)
                    for normal in ['instrumented', 'attachment-fixture']:
                        self.assertEqual(self.enabled(normal, event, selected), not pilot_enabled)

    def test_responsiveness_selection_runs_acceptance_and_excludes_pilot(self):
        """Keep focused acceptance admitted even when incompatible pilot inputs need rejection."""
        for selected in [False, True]:
            with self.subTest(maestro_pilot=selected):
                self.assertTrue(self.enabled('instrumented', 'workflow_dispatch', selected, True))
                self.assertFalse(self.enabled('attachment-fixture', 'workflow_dispatch', selected, True))
                self.assertFalse(self.enabled('maestro-pilot', 'workflow_dispatch', selected, True))
        instrumented = self.job('instrumented')
        self.assertIn('inputs.responsiveness_only && inputs.maestro_pilot', instrumented)
        self.assertIn('exit 2', instrumented)
        self.assertIn("inputs.responsiveness_only && 'responsiveness' || 'standard'", self.workflow)

    def test_media_sandbox_selection_excludes_unrelated_jobs(self):
        """A decoder campaign never silently becomes a Maestro or attachment campaign."""
        for selected in [False, True]:
            self.assertTrue(self.enabled('instrumented', 'workflow_dispatch', selected, media_sandbox=True))
            self.assertFalse(self.enabled('attachment-fixture', 'workflow_dispatch', selected, media_sandbox=True))
            self.assertFalse(self.enabled('maestro-pilot', 'workflow_dispatch', selected, media_sandbox=True))
        self.assertIn('inputs.media_sandbox_only && (inputs.maestro_pilot', self.job('instrumented'))

    def test_outbound_share_selection_excludes_unrelated_jobs(self):
        """A share qualification runs its connected lane without a pilot or attachment campaign."""
        for selected in [False, True]:
            self.assertTrue(self.enabled('instrumented', 'workflow_dispatch', selected, outbound_share=True))
            self.assertFalse(self.enabled('attachment-fixture', 'workflow_dispatch', selected, outbound_share=True))
            self.assertFalse(self.enabled('maestro-pilot', 'workflow_dispatch', selected, outbound_share=True))

    def test_mdk_adoption_selection_excludes_unrelated_jobs(self):
        """Admit focused native acceptance so conflicting pilot inputs reach its explicit rejection."""
        for selected in [False, True]:
            self.assertTrue(self.enabled('instrumented', 'workflow_dispatch', selected, mdk_adoption=True))
            self.assertFalse(self.enabled('attachment-fixture', 'workflow_dispatch', selected, mdk_adoption=True))
            self.assertFalse(self.enabled('maestro-pilot', 'workflow_dispatch', selected, mdk_adoption=True))
        self.assertIn('inputs.mdk_adoption_only && (inputs.maestro_pilot', self.job('instrumented'))

    def test_no_pilot_build_secrets_or_cancellation_of_normal_runs(self):
        """Check that the optional pilot cannot build, use secrets or cancel normal CI."""
        job = self.job('maestro-pilot')
        self.assertNotIn('gradlew', job)
        self.assertNotIn('secrets.', job)
        self.assertIn('actions: read', job)
        self.assertIn("&& 'android-maestro-pilot' || format('android-instrumented-{0}-{1}-{2}'", self.workflow)
        self.assertIn("cancel-in-progress: ${{ !(github.event_name == 'workflow_dispatch' && (inputs.maestro_pilot || inputs.media_startup_trace || inputs.mdk_qualification || inputs.mdk_preview_qualification)) }}", self.workflow)
        self.assertIn('if: always()', job)
        self.assertIn('retention-days: 7', job)
        self.assertIn('timeout-minutes: 15', job)
        self.assertNotIn('maestro_apk.py idle', job)

    def test_startup_trace_selects_only_connected_lane_and_rejects_conflicts(self):
        """Keep opt-in trace routing separate while invalid inputs reach explicit rejection."""
        for event in ('push', 'pull_request', 'workflow_dispatch'):
            for selected in (False, True):
                with self.subTest(event=event, maestro_pilot=selected):
                    self.assertTrue(self.enabled('instrumented', event, selected,
                                                 media_sandbox=True, startup_trace=True))
                    for excluded in ('attachment-fixture', 'maestro-pilot', 'maestro-runtime-build',
                                     'maestro-runtime', 'maestro-runtime-summary'):
                        self.assertFalse(self.enabled(excluded, event, selected,
                                                      media_sandbox=True, startup_trace=True))
        # Non-manual or conflicting selections must fail before running a trace.
        rejection = self.job('instrumented').split('      - name: Reject incompatible startup trace inputs', 1)[1]
        rejection = rejection.split('      - name:', 1)[0]
        self.assertIn("github.event_name != 'workflow_dispatch'", rejection)
        for field in ('media_sandbox_only', 'media_sandbox_api', 'maestro_pilot',
                      'responsiveness_only', 'outbound_share_only', 'mdk_adoption_only',
                      'review_demo_e2e', 'document_provider_matrix'):
            self.assertIn('inputs.' + field, rejection)
        self.assertIn('exit 2', rejection)

    def test_trace_rejection_and_cancellation_follow_dispatch_flags(self):
        """Evaluate actual workflow guards for valid, conflicting and default inputs."""
        rejection = self.job('instrumented').split('      - name: Reject incompatible startup trace inputs', 1)[1]
        reject = re.search(r'^        if: (.+)$', rejection, re.MULTILINE).group(1)
        cancel = re.search(r'^  cancel-in-progress: \$\{\{ (.+) \}\}$', self.workflow, re.MULTILINE).group(1)
        def evaluate(expression, event, fields):
            expression = expression.replace('&&', ' and ').replace('||', ' or ')
            expression = expression.replace('!inputs.', 'not inputs.').replace('!(', 'not (')
            return eval(expression, {'__builtins__': {}},
                        {'github': SimpleNamespace(event_name=event), 'inputs': SimpleNamespace(**fields)})
        defaults = dict(media_trace_target='healthy', media_startup_trace=False,
                        media_sandbox_only=True, media_sandbox_api='30',
                        maestro_pilot=False, responsiveness_only=False, outbound_share_only=False,
                        mdk_adoption_only=False, mdk_qualification=False, mdk_preview_qualification=False,
                        review_demo_e2e=False, document_provider_matrix=False)
        conflicts = ({}, {'media_sandbox_only': False}, {'media_sandbox_api': '34'},
                     *({field: True} for field in ('maestro_pilot', 'responsiveness_only',
                       'outbound_share_only', 'mdk_adoption_only', 'review_demo_e2e', 'document_provider_matrix')))
        for event in ('push', 'pull_request', 'workflow_dispatch'):
            for trace in (False, True):
                for conflict in conflicts:
                    fields = {**defaults, 'media_startup_trace': trace, **conflict}
                    with self.subTest(event=event, trace=trace, conflict=conflict):
                        self.assertEqual(evaluate(reject, event, fields),
                                         trace and (event != 'workflow_dispatch' or bool(conflict)))
                        self.assertEqual(evaluate(cancel, event, fields),
                                         not (event == 'workflow_dispatch' and (fields['maestro_pilot'] or trace)))

    def test_av_trace_job_admission_uses_complete_explicit_inputs(self):
        """Av trace job admission uses complete explicit inputs."""
        jobs=('attachment-fixture','instrumented','maestro-pilot','maestro-runtime-build',
              'maestro-runtime','maestro-runtime-summary','mdk-qualification','mdk-signed-preview')
        for api in ('30','36'):
            valid=dict(media_sandbox=True,startup_trace=True,trace_target='av',media_api=api)
            for job in jobs:
                with self.subTest(api=api,job=job):
                    self.assertEqual(self.enabled(job,'workflow_dispatch',False,**valid),job=='instrumented')
        invalid=[dict(trace_target='av'),dict(trace_target='av',mdk_qualification=True),
                 dict(trace_target='av',mdk_preview_qualification=True),dict(trace_target='other'),
                 dict(trace_target='av',startup_trace=True,media_sandbox=True,media_api='34'),
                 dict(trace_target='av',startup_trace=True,media_sandbox=True,review_demo=True),
                 dict(trace_target='av',startup_trace=True,media_sandbox=True,document_matrix=True)]
        for values in invalid:
            for selected in (False,True):
                for job in jobs:
                    with self.subTest(values=values,selected=selected,job=job):
                        self.assertFalse(self.enabled(job,'workflow_dispatch',selected,**values))
        for event in ('push','pull_request','schedule'):
            for job in jobs:
                self.assertFalse(self.enabled(job,event,False,media_sandbox=True,startup_trace=True,
                                              trace_target='av'))
        # A genuinely absent GitHub choice is empty, not an arbitrary missing-attribute fallback.
        for job in jobs:
            self.assertEqual(self.enabled(job,'workflow_dispatch',False,trace_target=''),
                             self.enabled(job,'workflow_dispatch',False,trace_target='healthy'))

    def test_av_trace_step_refusal_and_cancellation_use_actual_expressions(self):
        """Av trace step refusal and cancellation use actual expressions."""
        rejection=self.job('instrumented').split('      - name: Reject incompatible startup trace inputs',1)[1]
        reject=re.search(r'^        if: (.+)$',rejection,re.MULTILINE).group(1)
        cancel=re.search(r'^  cancel-in-progress: \$\{\{ (.+) \}\}$',self.workflow,re.MULTILINE).group(1)
        defaults=dict(media_trace_target='av',media_startup_trace=True,media_sandbox_only=True,
                      media_sandbox_api='30',maestro_pilot=False,responsiveness_only=False,
                      outbound_share_only=False,mdk_adoption_only=False,mdk_qualification=False,
                      mdk_preview_qualification=False,review_demo_e2e=False,document_provider_matrix=False)
        def evaluate(expression,event,fields):
            """Evaluate the actual selected workflow condition against synthetic event and job outcomes."""
            expression=expression.replace('&&',' and ').replace('||',' or ')
            expression=re.sub(r'!(?!=)','not ',expression).strip()
            return bool(eval(expression,{'__builtins__':{}},
                        {'github':SimpleNamespace(event_name=event),'inputs':SimpleNamespace(**fields)}))
        for api in ('30','36'):
            fields={**defaults,'media_sandbox_api':api}
            self.assertFalse(evaluate(reject,'workflow_dispatch',fields))
            self.assertFalse(evaluate(cancel,'workflow_dispatch',fields))
        for key,value in [('media_sandbox_api','34'),('media_sandbox_only',False),
                          ('maestro_pilot',True),('review_demo_e2e',True),('document_provider_matrix',True)]:
            self.assertTrue(evaluate(reject,'workflow_dispatch',{**defaults,key:value}))
        for event in ('push','pull_request','schedule'):
            self.assertTrue(evaluate(reject,event,defaults))
            self.assertTrue(evaluate(cancel,event,defaults))

    def test_real_journey_and_negative_control_keep_assertions(self):
        """Check real UI assertions, offline installation and observable failure control."""
        flow = (ROOT / '.maestro/onboarding.yaml').read_text()
        self.assertIn('clearState: false', flow)
        self.assertIn('all: deny', flow)
        self.assertIn('    visible: "Share your contact"', flow)
        self.assertIn('    text: "Sign in with an existing account"', flow)
        self.assertEqual(flow.count('- assertVisible: "Sign in with an existing account"'), 1)
        self.assertEqual(flow.count('- assertVisible: "Share your contact"'), 1)
        self.assertIn('- assertVisible: "Private key"', flow)
        self.assertIn('- assertNotVisible: "Private key"', flow)
        self.assertNotIn('inputText', flow)
        runner = (ROOT / 'scripts/run-maestro-pilot.sh').read_text()
        self.assertIn('MAESTRO_NEGATIVE_CONTROL_IMPOSSIBLE_3141', runner)
        entry = 'timeout --signal=TERM --kill-after=30s 10m python3 scripts/maestro_offline_batches.py'
        self.assertIn(entry, runner)
        self.assertNotIn('|| true', runner.split(entry, 1)[1])
        self.assertLess(runner.index('maestro_apk.py offline'), runner.index('install -t'))

    def test_pilot_retention_cannot_fail_required_baseline_verification(self):
        """Keep optional APK retention separate from required baseline verification."""
        workflow = (ROOT / '.github/workflows/android-ci.yml').read_text()
        def step(name):
            """Extract one named producer step for retention isolation checks."""
            return workflow.split(f'      - name: {name}\n', 1)[1].split('\n      - name:', 1)[0]
        baseline = step('Verify packaged Baseline Profile assets')
        stage = step('Stage the existing APK for optional Maestro testing')
        upload = step('Retain the existing APK for optional Maestro testing')
        self.assertNotIn('continue-on-error:', baseline)
        self.assertNotIn('maestro_apk.py', baseline)
        self.assertIn('verify-baseline-profile.sh', baseline)
        self.assertIn('mergeDevZapstoreBenchmarkReleaseArtProfile/baseline-prof.txt', baseline)
        self.assertIn('continue-on-error: true', stage)
        self.assertIn('continue-on-error: true', upload)
        self.assertIn("if: steps.maestro_stage.outcome == 'success'", upload)
        condition = re.search(r'^        if: >-\n((?:          .+\n)+)', stage, re.MULTILINE)
        expression = ' '.join(line.strip() for line in condition.group(1).splitlines())
        expression = expression.replace('&&', ' and ').replace('||', ' or ')
        for event, ref, internal, supported in (
            ('push', 'refs/heads/master', True, True),
            ('push', 'refs/heads/develop', True, False),
            ('pull_request', 'refs/pull/1/merge', True, True),
            ('pull_request', 'refs/pull/1/merge', False, False),
            ('schedule', 'refs/heads/master', True, False),
            ('workflow_dispatch', 'refs/heads/master', True, False),
        ):
            for phase in ('tooling', 'baseline'):
                with self.subTest(event=event, ref=ref, internal=internal, phase=phase):
                    repo = pilot.REPOSITORY if internal else 'someone/fork'
                    github = SimpleNamespace(event_name=event, ref=ref, repository=pilot.REPOSITORY,
                        event=SimpleNamespace(pull_request=SimpleNamespace(
                            head=SimpleNamespace(repo=SimpleNamespace(full_name=repo)))))
                    enabled = eval(expression, {'__builtins__': {}},
                                   {'github': github, 'matrix': SimpleNamespace(phase=phase)})
                    self.assertEqual(enabled, phase == 'baseline' and supported)


if __name__ == '__main__':
    unittest.main()
