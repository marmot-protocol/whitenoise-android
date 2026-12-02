"""Run bounded Maestro slices against a generated, loopback-only native fixture."""

import argparse
import json
import math
import os
from pathlib import Path
import re
import selectors
import subprocess
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

try:
    from scripts.maestro_credential import DisposableCredential, PIN, accepted_unlock, credential_state
    from scripts.maestro_screen_coverage import flow_assertions
except ModuleNotFoundError:
    from maestro_credential import DisposableCredential, PIN, accepted_unlock, credential_state
    from maestro_screen_coverage import flow_assertions

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'dev.ipf.whitenoise.android.maestrolab'
HOST = 'dev.ipf.whitenoise.android.maestro.MaestroRuntimeHostTest'
RUNNER = 'dev.ipf.whitenoise.android.maestro.MaestroFixtureRunner'
# These production renderings expose no action callback for the maintained observation.
DICTATION_STATUS_SCENARIOS = frozenset('dictation-status-' + phase for phase in (
    'ready', 'remaining', 'transcribing', 'closing', 'unavailable', 'other-chat', 'target-gone', 'protected'))
OBSERVATION_SCENARIOS = frozenset({"extra-wait-signout", "extra-wait-wipe", "modal-widget-removed", "nostr-image-failure",
    "surface-onboarding-first-run-chats",
    "selection-conversation-loading", "surface-onboarding-welcome", "surface-onboarding-signin", "surface-onboarding-signup", "extra-message-pending-failed",
    "startup-loading", "startup-destination-loading", "tts-return", "selection-quick-cue", "extra-message-pending-loading", "extra-message-footer", "startup-terminal", "startup-projection-loading", "startup-projection-terminal",
    "surface-rejoin-cancel", "extra-message-mention-cancel", "extra-notification-scope-cancel", "extra-native-library-menu",
    "update-reminder-idle", "update-reminder-disabled"}) | DICTATION_STATUS_SCENARIOS

SUITES = ('navigation', 'settings', 'conversation', 'preferences', 'advanced', 'connectors', 'groups', 'creation', 'actions', 'polls', 'folders', 'nested', 'reader', 'composer', 'developer', 'support', 'ballots', 'profiles', 'chats', 'chatstate', 'consent', 'keys', 'search', 'permissions', 'reports', 'acquisition', 'speech', 'speech-validation', 'dictation', 'reactions', 'alert-dialogs', 'smart-folders', 'account-guards', 'account-actions', 'app-lock', 'settings-lifecycle', 'speech-persistence', 'profile-text', 'folder-rules', 'relay-validation', 'inbound-share', 'presentation', 'modals')
MAX_CASES_PER_SHARD = 4
CASE_RESERVE_SECONDS = 660
# Measured overruns only: two save-and-reopen cycles plus two Advanced reveals take about 140 s.
UI_TIMEOUTS = {'polls-question-boundary': 240, 'folder-rules-replace-saved-confirm': 180,
               'reader-dictation-send-viewport': 240, 'reader-cross-chat-send-viewport': 240,
               'reader-dictation-send-multiple-unread': 240}
CAMPAIGN_SECONDS = MAX_CASES_PER_SHARD * CASE_RESERVE_SECONDS
CASES = json.loads((ROOT / 'config/maestro-runtime-cases.json').read_text())['cases']
VIEWPORT_CASES = {'reader-article-viewport', 'reader-post-send-viewport', 'reader-dictation-send-viewport', 'reader-cross-chat-send-viewport', 'reader-dictation-send-multiple-unread'}


def receipt(text, generation, flag):
    """A stale, partial or foreign fixture receipt cannot certify this case."""
    result = json.loads(text)
    if result.get('generation') != generation or result.get(flag) is not True:
        raise ValueError(f'Missing matching fixture {flag} receipt')
    return result


def ui_result(path, name):
    """Require one named successful UI assertion and a finite nonnegative duration."""
    cases = list(ET.parse(path).getroot().iter('testcase'))
    if len(cases) != 1 or cases[0].get('name') != name:
        raise ValueError('Missing, duplicate or unexpected Maestro case')
    case = cases[0]
    if case.get('status') != 'SUCCESS' or any(child.tag in ('failure', 'error', 'skipped') for child in case):
        raise ValueError('Maestro case did not pass')
    seconds = float(case.get('time', '0'))
    if not math.isfinite(seconds) or seconds < 0:
        raise ValueError('Invalid Maestro duration')
    return seconds


def command(arguments, **kwargs):
    """Run a bounded device command and propagate transport or nonzero-exit failures."""
    return subprocess.run(arguments, check=True, timeout=30, capture_output=True, text=True, **kwargs).stdout


def run_viewport_ui(name, directory, generation, adb):
    """Keep the rendered transition, including frames drawn while Maestro's tap is settling."""
    app_pid = command(adb + ['shell', 'pidof', PACKAGE]).strip()
    if not re.fullmatch(r'[1-9][0-9]*', app_pid):
        raise ValueError('Expected one viewport fixture process')
    remote = f'/data/local/tmp/wn-viewport-{generation}.mp4'
    with (directory / 'screenrecord.txt').open('w') as log:
        recorder = subprocess.Popen(
            adb + ['shell', f'echo $$; exec screenrecord --time-limit 180 --size 540x1200 --bit-rate 1500000 {remote}'],
            stdout=subprocess.PIPE, stderr=log, text=True,
        )
        pid = None
        try:
            with selectors.DefaultSelector() as selector:
                selector.register(recorder.stdout, selectors.EVENT_READ)
                if selector.select(timeout=10):
                    handle = recorder.stdout.readline().strip()
                    if re.fullmatch(r'[1-9][0-9]*', handle):
                        pid = handle
            if pid is None:
                raise ValueError('Could not start the disposable screen recorder')
            return run_ui(name, directory)
        finally:
            try:
                if recorder.poll() is None and pid is not None:
                    try:
                        command(adb + ['shell', 'kill', '-2', pid])
                    except subprocess.CalledProcessError as error:
                        if 'No such process' not in error.stderr:
                            raise
                if recorder.poll() is None and pid is None:
                    recorder.terminate()
                recorder.wait(timeout=10)
                if pid is not None:
                    command(adb + ['pull', remote, str(directory / 'viewport-motion.mp4')])
            finally:
                if recorder.poll() is None:
                    recorder.kill()
                    recorder.wait(timeout=5)
                recorder.stdout.close()
                command(adb + ['shell', 'rm', '-f', remote])
                geometry = command(adb + ['logcat', '-d', f'--pid={app_pid}', '-v', 'monotonic',
                                          'WNViewportReplay:I', '*:S'])
                (directory / 'viewport-geometry.txt').write_text(geometry)
                if 'WNViewportReplay' not in geometry:
                    raise ValueError('Viewport geometry was not captured')


def uses_fixture_credential(case):
    """App Lock and raw private-key access both exercise a real disposable Android PIN."""
    return case['postcondition'].startswith(('app-lock-credential-', 'private-key-copy-'))


def run_case(name, reports):
    """One generation owns setup, visible UI, optional peer proof, and mandatory cleanup."""
    generation = uuid.uuid4().hex
    directory = reports / name
    directory.mkdir()
    if name == 'reader-post-send-viewport':
        return run_motion_fixture(name, directory, generation, duration_scale=5)
    if name in VIEWPORT_CASES or CASES[name].get('presentation') == 'surface-animated-avatar':
        return run_motion_fixture(name, directory, generation)
    if not uses_fixture_credential(CASES[name]):
        return run_fixture(name, directory, generation)
    # Baseline and restoration probes instantiate the same guarded Application as the UI host.
    # Suppress boot before the first read-only probe, not only after installing its owned PIN.
    disable_fixture_boot_receiver()
    credential = DisposableCredential(generation, directory)
    result = {'case': name, 'generation': generation, **CASES[name], 'passed': False, 'cleanup_safe': False}
    try:
        credential.install()
        result = run_fixture(name, directory, generation)
    except Exception as error:
        result['failure'] = f'{type(error).__name__}: {error}'
    finally:
        try:
            credential.restore()
        except Exception as error:
            result['credential_failure'] = f'{type(error).__name__}: {error}'
            result['passed'] = False
            result['cleanup_safe'] = False
        (directory / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    return result


def run_motion_fixture(name, directory, generation, duration_scale=1):
    """Only this disposable emulator case enables motion, with checked restoration after native cleanup."""
    adb = ['adb', '-s', 'emulator-5554', 'shell', 'settings']
    key = 'animator_duration_scale'
    baseline = None
    result = {'case': name, 'generation': generation, **CASES[name], 'passed': False, 'cleanup_safe': False}
    try:
        observed = command(adb + ['get', 'global', key]).strip()
        if observed != 'null' and not re.fullmatch(r'[0-9]+(?:[.][0-9]+)?', observed):
            raise ValueError('Unqualified emulator motion baseline')
        baseline = observed
        command(adb + ['put', 'global', key, str(duration_scale)])
        if float(command(adb + ['get', 'global', key]).strip()) != duration_scale:
            raise ValueError('Emulator motion setting was not applied')
        result = run_fixture(name, directory, generation)
    except Exception as error:
        result['failure'] = f'{type(error).__name__}: {error}'
    finally:
        if baseline is not None:
            try:
                restore = ['delete', 'global', key] if baseline == 'null' else ['put', 'global', key, baseline]
                command(adb + restore)
                if command(adb + ['get', 'global', key]).strip() != baseline:
                    raise ValueError('Emulator motion baseline was not restored')
                result['motion_restored'] = True
            except Exception as error:
                result['motion_failure'] = f'{type(error).__name__}: {error}'
                result['passed'] = False
                result['cleanup_safe'] = False
        (directory / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    return result


def fixture_account_count(fixture):
    """Only the explicit six-member native roster scenario changes the account inventory."""
    return 6 if fixture == 'large-roster' else 3


def disable_fixture_boot_receiver():
    """Require the isolated test-only APK's receiver disabled before any fixture/probe Application."""
    # A fresh AVD can deliver BOOT_COMPLETED while the native fixture is still being prepared.
    # Suppress only this disposable package's production boot entry point, before clearing or launching it.
    boot = f'{PACKAGE}/dev.ipf.whitenoise.android.notifications.BackgroundConnectionBootReceiver'
    if not command(['adb', '-s', 'emulator-5554', 'shell', 'pm', 'disable', '--user', '0', boot]).strip().endswith('new state: disabled'):
        raise ValueError('Isolated fixture boot receiver was not disabled')


def presentation_arguments(case):
    """Only maintained production fixtures may replace content in the isolated test Activity."""
    scenario = case.get('presentation')
    if scenario is None:
        if case.get('postcondition') in {'presentation-checked', 'presentation-observed'}:
            raise ValueError('Missing production presentation fixture')
        return []
    actions = case.get('presentation_actions', [])
    if case.get('postcondition') == 'presentation-observed':
        if scenario not in OBSERVATION_SCENARIOS or actions != []:
            raise ValueError('Invalid callback-free production observation')
        return ['-e', 'presentationScenario', scenario, '-e', 'presentationActions', 'none']
    if (case.get('postcondition') != 'presentation-checked' or not isinstance(scenario, str)
            or not re.fullmatch('[a-z][a-z0-9-]+', scenario)
            or not isinstance(actions, list) or not actions
            or any(not isinstance(action, str) or not re.fullmatch('[a-z][a-z0-9-]+', action) for action in actions)):
        raise ValueError('Invalid production presentation fixture')
    return ['-e', 'presentationScenario', scenario, '-e', 'presentationActions', ','.join(actions)]


def qualify_presentation(case, verified):
    """Dispatch proof and explicit non-cancellable observation retain different acceptance boundaries."""
    if case['postcondition'] not in {'presentation-checked', 'presentation-observed'}:
        return
    presentation_arguments(case)
    observed = verified.get('presentation')
    observing = case['postcondition'] == 'presentation-observed'
    if (not isinstance(observed, dict) or observed.get('verified') is not True
            or observed.get('scenario') != case.get('presentation')
            or observed.get('callbacks') != case.get('presentation_actions')
            or (observing and observed.get('observationOnly') is not True)
            or (not observing and observed.get('observationOnly') is True)):
        raise ValueError('Production presentation dispatch was not verified')
    scenario = case['presentation']
    if scenario in {f'modal-translation-{suffix}' for suffix in ('missing', 'unverified', 'detection', 'model', 'engine')}:
        acquisition = observed.get('translationAcquisition')
        if (not isinstance(acquisition, dict) or acquisition.get('enginePackageAbsent') is not True
                or acquisition.get('package') != 'dev.davidv.translator'
                or acquisition.get('acquisitionRoute') not in ('ZAPSTORE', 'GITHUB_RELEASE')):
            raise ValueError('Actual native translation acquisition prerequisites were not retained')
    if scenario == 'nostr-image-failure' and (
            type(observed.get('nostrImageLoads')) is not int or observed['nostrImageLoads'] != 2):
        raise ValueError('Image Retry did not verify exactly two loader requests')
    copies = (scenario.startswith('feedback-') and scenario.endswith('copyable')) or scenario in {
        'text-dialog-copy', 'surface-profile-qr-copy', 'modal-local-delete-copy'}
    if copies and any(observed.get(field) is not True for field in (
            'clipboardBaselineCleared', 'clipboardVerified', 'clipboardCleared', 'clipboardDialogCleanupVerified')):
        raise ValueError('Actual fresh presentation clipboard copy and cleanup were not verified')


def run_fixture(name, directory, generation):
    """Native fixture lifetime; outer credential ownership covers early setup and launch failures."""
    relative = f'files/maestro-{generation}'
    adb = ['adb', '-s', 'emulator-5554']
    def read(flag):
        """Read only the current generated fixture receipt from the isolated package."""
        return command(adb + ['shell', 'run-as', PACKAGE, 'cat', f'{relative}/{flag}.json'])
    disable_fixture_boot_receiver()
    if command(adb + ['shell', 'pm', 'clear', PACKAGE]).strip() != 'Success':
        raise ValueError('Isolated fixture data reset failed before instrumentation')
    # Restore Android's fresh-install permission state after a preceding grant or denial.
    permission = 'android.permission.POST_NOTIFICATIONS'
    command(adb + ['shell', 'pm', 'revoke', PACKAGE, permission])
    command(adb + ['shell', 'pm', 'clear-permission-flags', PACKAGE, permission, 'user-set', 'user-fixed'])
    viewport_arguments = []
    if name in {'reader-dictation-send-viewport', 'reader-cross-chat-send-viewport', 'reader-dictation-send-multiple-unread'}:
        command(adb + ['shell', 'pm', 'grant', PACKAGE, permission])
        command(adb + ['shell', 'pm', 'grant', PACKAGE, 'android.permission.RECORD_AUDIO'])
        viewport_arguments = ['-e', 'viewportDictation', 'true']
    if CASES[name]['postcondition'] == 'camera-denied':
        camera = 'android.permission.CAMERA'
        command(adb + ['shell', 'pm', 'revoke', PACKAGE, camera])
        command(adb + ['shell', 'pm', 'clear-permission-flags', PACKAGE, camera, 'user-set', 'user-fixed'])
    fixture = CASES[name].get('fixture', 'basic')
    _, hashes = flow_assertions(ROOT / f'.maestro/runtime/{name}.yaml', ROOT)
    record = {'case': name, 'generation': generation, 'passed': False, 'cleanup_safe': False,
              'flow_sha256': hashes, **CASES[name]}
    failure = None
    with (directory / 'instrumentation.txt').open('w') as log:
        process = subprocess.Popen(adb + ['shell', 'am', 'instrument', '-w', '-r',
                                         '-e', 'class', HOST, '-e', 'fixtureGeneration', generation,
                                         '-e', 'postcondition', CASES[name]['postcondition'],
                                         '-e', 'fixtureScenario', fixture,
                                         *viewport_arguments,
                                         *presentation_arguments(CASES[name]),
                                         f'{PACKAGE}.test/{RUNNER}'], stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 120
            while True:
                if process.poll() is not None:
                    raise ValueError('Fixture instrumentation ended before readiness')
                try:
                    ready = receipt(read('ready'), generation, 'ready')
                    if (ready.get('accounts') != fixture_account_count(fixture)
                            or ready.get('fixture') != fixture or ready.get('uiObserver') != 'maestro'):
                        raise ValueError('Fixture account inventory mismatch')
                    if (CASES[name]['postcondition'] == 'app-lock-unavailable'
                            and ready.get('appLockFixtureNoCredential') is not True):
                        raise ValueError('Actual no-credential app-lock prerequisite was not verified')
                    if (CASES[name]['postcondition'].startswith('app-lock-credential-')
                            and ready.get('appLockFixtureCredential') is not True):
                        raise ValueError('Actual synthetic app-lock prerequisite was not verified')
                    break
                except (subprocess.CalledProcessError, json.JSONDecodeError):
                    if time.monotonic() >= deadline:
                        raise TimeoutError('Fixture setup deadline exceeded')
                    time.sleep(1)
            (directory / 'ready.json').write_text(json.dumps(ready, indent=2) + '\n')
            if name in VIEWPORT_CASES:
                result = run_viewport_ui(name, directory, generation, adb)
            else:
                result = run_ui(name, directory)
            if result.returncode != 0:
                raise ValueError(f'Maestro exit {result.returncode}')
            record['seconds'] = ui_result(directory / 'junit.xml', name)
        except Exception as error:
            failure = error
            record['failure'] = f'{type(error).__name__}: {error}'
        finally:
            # Setup lives in the generation directory removed after successful verification.
            retain_fixture_diagnostic(directory, record, 'setup.json',
                                      adb + ['shell', 'run-as', PACKAGE, 'cat', f'{relative}/setup.json'])
            # Stop only this generated host; do not reset an installed user package.
            try:
                if process.poll() is None:
                    command(adb + ['shell', 'run-as', PACKAGE, 'touch', f'{relative}/finish'])
                    process.wait(timeout=60)
                closed = receipt(read('closed'), generation, 'closed')
                (directory / 'closed.json').write_text(json.dumps(closed, indent=2) + '\n')
                record['cleanup_safe'] = True
                verified = receipt(read('verified'), generation, 'verified')
                (directory / 'verified.json').write_text(json.dumps(verified, indent=2) + '\n')
                qualify_presentation(CASES[name], verified)
                if (CASES[name]['postcondition'].startswith('speech-rate-')
                        and verified.get('speechRateVerified') is not True):
                    raise ValueError('Persisted speech rate was not verified')
                if (CASES[name]['postcondition'].startswith('public-profile-')
                        and verified.get('publicProfileVerified') is not True):
                    raise ValueError('Authoritative public profiles were not verified')
                if (CASES[name]['postcondition'].startswith('smart-rule-')
                        and verified.get('smartFolderRuleVerified') is not True):
                    raise ValueError('Persisted smart-folder rules were not verified')
                if (CASES[name]['postcondition'].startswith('folder-details-')
                        and verified.get('folderDetailsVerified') is not True):
                    raise ValueError('Persisted folder metadata and account isolation were not verified')
                if (CASES[name]['postcondition'] == 'relay-lists-unchanged'
                        and verified.get('relayListsVerified') is not True):
                    raise ValueError('Unchanged native relay lists were not verified')
                if (CASES[name]['postcondition'] == 'global-library-empty'
                        and verified.get('globalLibraryVerified') is not True):
                    raise ValueError('Actual empty native attachment timelines were not verified')
                if (CASES[name]['postcondition'].startswith('private-key-copy-')
                        and verified.get('privateKeyCopyVerified') is not True):
                    raise ValueError('Actual private-key clipboard sensitivity and cleanup were not verified')
                if (CASES[name]['postcondition'].startswith('public-key-copy-')
                        and verified.get('publicKeyCopyVerified') is not True):
                    raise ValueError('Actual public-key clipboard and cleanup were not verified')
                if (CASES[name]['postcondition'].startswith('poll-copy-')
                        and verified.get('pollClipboardVerified') is not True):
                    raise ValueError('Actual poll question/options clipboard and cleanup were not verified')
                if (CASES[name]['postcondition'].startswith('account-action-')
                        and verified.get('accountActionVerified') is not True):
                    raise ValueError('Authoritative account action and retained private state were not verified')
                if (CASES[name]['postcondition'] == 'app-lock-unavailable'
                        and verified.get('appLockVerified') is not True):
                    raise ValueError('Actual no-credential app-lock state was not verified')
                if CASES[name]['postcondition'].startswith('app-lock-credential-'):
                    observed = credential_state(ready, verified, CASES[name]['postcondition'])
                    trace = command(adb + ['logcat', '-d', '-v', 'threadtime', 'WNAppUnlock:I', '*:S'])
                    (directory / 'app-unlock-trace.txt').write_text(trace[-256000:])
                    proof = accepted_unlock(trace, ready.get('nativePid'),
                                            2 if CASES[name]['postcondition'] == 'app-lock-credential-warm-disabled' else 1)
                    if any(proof.get(key) != observed.get(key) for key in ('cancelledSession', 'acceptedSession')):
                        raise ValueError('Native observation and real app callback disagree')
                    (directory / 'credential-accepted.json').write_text(
                        json.dumps({'generation': generation, **proof}, indent=2) + '\n')
                if (CASES[name]['postcondition'].startswith('share-request-')
                        and verified.get('shareImportVerified') is not True):
                    raise ValueError('Actual inbound share recovery and no-send proof was not verified')
                if process.returncode != 0 or 'OK (1 test)' not in (directory / 'instrumentation.txt').read_text():
                    raise ValueError('Fixture instrumentation or cleanup failed')
                if failure is None:
                    record['passed'] = True
                command(adb + ['shell', 'run-as', PACKAGE, 'rm', '-r', relative])
            except Exception as error:
                record['cleanup_failure'] = f'{type(error).__name__}: {error}'
                record['passed'] = False
            finally:
                if process.poll() is None:
                    record['passed'] = False
                    record['cleanup_safe'] = False
                    try:
                        command(adb + ['shell', 'am', 'force-stop', PACKAGE])
                    except (subprocess.CalledProcessError, subprocess.TimeoutExpired, OSError) as error:
                        record['stop_failure'] = f'{type(error).__name__}: {error}'
                    finally:
                        process.terminate()
                        try:
                            process.wait(timeout=10)
                        except subprocess.TimeoutExpired:
                            process.kill()
                            process.wait(timeout=10)
                # Native verification starts only after finish. Capture its warnings after that
                # process ends, including failed cleanup, rather than before issuing finish.
                retain_fixture_diagnostic(
                    directory, record, 'emulator-errors.txt',
                    adb + ['logcat', '-d', '-v', 'brief', 'AndroidRuntime:E', 'TestRunner:V', 'MaestroShareProof:W',
                           'UiAutomation:V', 'UiAutomationConnection:V', 'AccessibilityManagerService:V',
                           'ActivityManager:I', 'Maestro:V', '*:S'],
                )
                (directory / 'result.json').write_text(json.dumps(record, indent=2) + '\n')
    return record


def retain_fixture_diagnostic(directory, record, filename, arguments):
    """Optional bounded diagnostics preserve the original UI/native failure and cleanup verdict."""
    try:
        diagnostic = command(arguments)
        (directory / filename).write_text(diagnostic[-256000:])
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired, OSError) as error:
        record.setdefault('diagnostic_failures', []).append(f'{filename}: {type(error).__name__}')


def private_ui_result(source, destination, name):
    """Retain actual case count/status/time and failure markers without raw UI diagnostics."""
    if not source.exists():
        return
    if source.stat().st_size > 1_048_576:
        raise ValueError('Private UI report exceeds its bound')
    original = list(ET.parse(source).getroot().iter('testcase'))
    report = ET.Element('testsuite')
    for case in original:
        seconds = case.get('time', '0')
        try:
            valid_time = math.isfinite(float(seconds)) and float(seconds) >= 0
        except ValueError:
            valid_time = False
        status = case.get('status')
        safe = ET.SubElement(report, 'testcase', {
            'name': name if case.get('name') == name else 'Unexpected private UI case',
            'status': status if status in ('SUCCESS', 'FAILURE', 'ERROR', 'SKIPPED') else 'INVALID',
            'time': seconds if valid_time else 'INVALID',
        })
        for child in case:
            if child.tag in ('failure', 'error', 'skipped'):
                ET.SubElement(safe, child.tag).text = 'Private UI diagnostic withheld'
    ET.ElementTree(report).write(destination, encoding='utf-8', xml_declaration=True)


def run_ui(name, directory):
    """Run once; private-key UI captures stay temporary even on failure or timeout."""
    if CASES[name]['postcondition'].startswith('private-key-copy-'):
        with tempfile.TemporaryDirectory(prefix='maestro-private-ui-') as temporary:
            private = Path(temporary)
            try:
                return invoke_ui(name, private)
            finally:
                private_ui_result(private / 'junit.xml', directory / 'junit.xml', name)
    runner_memory_snapshot(directory, 'before')
    try:
        return invoke_ui(name, directory)
    finally:
        runner_memory_snapshot(directory, 'after')


def runner_memory_snapshot(directory, phase):
    """Keep numerical host diagnostics when emulator loss prevents Android log capture.

    These optional counters contain no UI, process names, command lines or
    credentials. Missing counters never replace the actual UI outcome.
    """
    if phase not in ('before', 'after'):
        raise ValueError('Known UI boundary required')
    sources = {
        'memory_kib': ('/proc/meminfo', {'MemTotal', 'MemAvailable', 'SwapTotal', 'SwapFree'}),
        'kernel': ('/proc/vmstat', {'oom_kill'}),
        'cgroup': ('/sys/fs/cgroup/memory.events', {'low', 'high', 'max', 'oom', 'oom_kill', 'oom_group_kill'}),
    }
    record = {'schema': 1, 'phase': phase}
    for kind, (source, allowed) in sources.items():
        values = {}
        try:
            for line in Path(source).read_text(encoding='ascii').splitlines():
                fields = line.split()
                key = fields[0].removesuffix(':') if fields else ''
                if (key in allowed and len(fields) >= 2 and len(fields[1]) <= 20
                        and fields[1].isascii() and fields[1].isdigit()):
                    values[key] = int(fields[1])
            record[kind] = {'available': bool(values), 'values': values}
        except (OSError, UnicodeError):
            record[kind] = {'available': False, 'values': {}}
    try:
        (directory / f'runner-memory-{phase}.json').write_text(json.dumps(record, indent=2) + '\n')
    except OSError:
        # Optional host diagnostics must not turn a CLI failure/timeout into another result.
        pass


def invoke_ui(name, directory):
    """Bound the real CLI, including parse errors which produce no JUnit."""
    navigation = os.environ.get('MAESTRO_NAVIGATION_MODE', 'button')
    if navigation not in ('button', 'gesture'):
        raise ValueError('Qualified navigation mode required')
    credential_arguments = (['-e', f'APP_LOCK_FIXTURE_PIN={PIN}']
                            if uses_fixture_credential(CASES[name]) else [])
    # The driver listens on-device too; a host-free ephemeral port can collide with
    # the native loopback relay there. One sequential driver owns this emulator.
    with (directory / 'maestro-output.txt').open('w') as log:
        return subprocess.run(['maestro', '--device', 'emulator-5554', '--driver-host-port', '7001',
                               'test', '--format', 'JUNIT',
                               '-e', f'MAESTRO_NAVIGATION_MODE={navigation}', *credential_arguments,
                               '--output', str(directory / 'junit.xml'), '--debug-output', str(directory / 'debug'),
                               '--test-output-dir', str(directory / 'screenshots'),
                               str(ROOT / '.maestro/runtime' / f'{name}.yaml')],
                              timeout=UI_TIMEOUTS.get(name, 120), check=False,
                              stdout=log, stderr=subprocess.STDOUT)


def case_selection(suite, partition):
    """Partition a logical suite into disjoint slices with a maximum of four cases."""
    selected = [name for name, case in CASES.items() if case['suite'] == suite]
    partitions = (len(selected) + MAX_CASES_PER_SHARD - 1) // MAX_CASES_PER_SHARD
    if suite not in SUITES or not 1 <= partition <= partitions:
        raise ValueError('Unknown runtime suite partition')
    start = (partition - 1) * MAX_CASES_PER_SHARD
    cases = selected[start:start + MAX_CASES_PER_SHARD]
    if (not 1 <= len(cases) <= MAX_CASES_PER_SHARD
            or any(not re.fullmatch(r'[a-z][a-z0-9]*(?:-[a-z0-9]+)+', name) for name in cases)):
        raise ValueError('Suite case budget or allowlist invalid')
    return cases


def main():
    """Run an admitted emulator slice, persist every outcome and fail incomplete campaigns."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--suite', choices=SUITES, required=True)
    parser.add_argument('--reports', type=Path, required=True)
    parser.add_argument('--partition', type=int, default=1)
    args = parser.parse_args()
    if os.environ.get('GITHUB_ACTIONS') != 'true':
        parser.error('Disposable GitHub Actions emulator required')
    if command(['adb', '-s', 'emulator-5554', 'shell', 'getprop', 'ro.kernel.qemu']).strip() != '1':
        parser.error('Disposable emulator required')
    try:
        selected = case_selection(args.suite, args.partition)
    except ValueError as error:
        parser.error(str(error))
    args.reports.mkdir(parents=True, exist_ok=False)
    results = []
    deadline = time.monotonic() + CAMPAIGN_SECONDS
    stop_reason = 'Prior fixture teardown did not certify safe continuation'
    try:
        for name in selected:
            if time.monotonic() + CASE_RESERVE_SECONDS > deadline:
                stop_reason = 'Campaign budget cannot admit another complete setup, UI and teardown'
                break
            result = run_case(name, args.reports)
            results.append(result)
            if not result['cleanup_safe']:
                break
    finally:
        completed = {result['case'] for result in results}
        results.extend({'case': name, 'passed': False, 'not_run': True,
                        'failure': stop_reason}
                       for name in selected if name not in completed)
        summary = {'suite': args.suite, 'partition': args.partition, 'expected': selected, 'results': results,
                   'evidence_complete': len(results) == len(selected) and all(case['passed'] for case in results)}
        (args.reports / 'results.json').write_text(json.dumps(summary, indent=2) + '\n')
    if not summary['evidence_complete']:
        parser.exit(1, 'Runtime campaign contains failed or unexecuted cases\n')


if __name__ == '__main__':
    main()
