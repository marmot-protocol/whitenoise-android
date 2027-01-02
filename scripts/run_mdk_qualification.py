"""Hosted-only populated native upgrade and recovery qualification on one explicitly selected emulator."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools/attachment-fixture'))
from fixture_relay import FixtureRelay
from fixture_server import FixtureServer

APP = 'dev.ipf.whitenoise.android.mdkqualification'
RUNNER = APP + '.test/dev.ipf.whitenoise.android.qualification.QualificationRunner'
UPGRADE = 'dev.ipf.whitenoise.android.qualification.MarmotUpgradeFixtureTest'
RECOVERY = 'dev.ipf.whitenoise.android.state.MarmotKitRecoveryQualificationTest'
KEY_MIGRATION = 'dev.ipf.whitenoise.android.state.MarmotKeyMigrationQualificationTest'
RETAINED_CHAT = 'Nightly upgrade qualification'
RECOVERY_CASES = {
    'offlineReplayBeyondTheRelayClampRecoversEveryMessage',
    'oneSenderBeyondTheReorderToleranceRecoversEveryMessage',
    'offlineReplayAfterTheLookbackRecoversEveryMessage',
    'healthyAccountReceivesAfterLocalDeletionAndRestart',
    'epochGapIsRecoveredFromTheNewestEventsWhenComparisonFails',
    'catchingUpRefusalIsAcknowledgedForOneChange',
    'retryAfterAnIncompleteLookupCreatesExactlyOneGroup',
}
REPORTS = Path('build/mdk-qualification')


def adb(*arguments, timeout=120, binary=False):
    """Never target an implicit device or any serial outside the CI emulator."""
    result = subprocess.run(['adb', '-s', 'emulator-5554', *arguments], check=True,
                            capture_output=True, text=not binary, timeout=timeout)
    return result.stdout


def retain_command_failure(name, error):
    """Preserve bounded adb diagnostics so transport, platform and app failures remain distinguishable."""
    parts = [type(error).__name__]
    for label, value in (('stdout', getattr(error, 'stdout', None)), ('stderr', getattr(error, 'stderr', None))):
        if isinstance(value, bytes):
            value = value.decode('utf-8', errors='replace')
        parts.append(label + ':\n' + (value or '')[-32768:])
    (REPORTS / f'{name}-command-error.txt').write_text('\n'.join(parts) + '\n')


def retain_device_health(prefix=''):
    """Retain phase-specific emulator diagnostics before a later recovery process can replace the evidence."""
    for name, command in (
        ('activity-service', ('shell', 'service', 'check', 'activity')),
        ('package-service', ('shell', 'service', 'check', 'package')),
        ('boot-completed', ('shell', 'getprop', 'sys.boot_completed')),
        ('crash-log', ('logcat', '-b', 'crash', '-d', '-t', '120')),
        ('process-log', ('logcat', '-b', 'main', '-b', 'system', '-d',
                         'AndroidRuntime:E', 'DEBUG:F', 'ActivityManager:I', '*:S')),
    ):
        try:
            output = adb(*command, timeout=10)
        except subprocess.SubprocessError as error:
            retain_command_failure(prefix + name, error)
        else:
            if name == 'process-log':
                output = ''.join(output.splitlines(keepends=True)[-200:])
            (REPORTS / f'{prefix}{name}.txt').write_text(output[-32768:])


def instrument(name, test_class, expected, extra=()):
    """Require each named case's terminal PASS; a zero adb exit or ignored test cannot qualify it."""
    print(f'{name}: starting native qualification', flush=True)
    try:
        output = adb('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', test_class,
                     *extra, RUNNER, timeout=1200)
    except (subprocess.TimeoutExpired, subprocess.CalledProcessError) as error:
        retain_command_failure(name, error)
        partial = error.stdout or b''
        if isinstance(partial, bytes):
            partial = partial.decode('utf-8', errors='replace')
        (REPORTS / f'{name}.txt').write_text(partial + '\nHOST_COMMAND_FAILED: qualification incomplete\n')
        retain_device_health(name + '-')
        raise
    (REPORTS / f'{name}.txt').write_text(output)
    statuses = {}
    current = {}
    for line in output.splitlines():
        if line.startswith('INSTRUMENTATION_STATUS: '):
            key, _, value = line.removeprefix('INSTRUMENTATION_STATUS: ').partition('=')
            current[key] = value
        elif line.startswith('INSTRUMENTATION_STATUS_CODE: '):
            code = int(line.split(': ', 1)[1])
            if 'test' in current and code != 1:
                statuses[current['test']] = code
            current = {}
    passed = {case for case, code in statuses.items() if code == 0}
    skipped = {case for case, code in statuses.items() if code == -3}
    unexpected = {case: code for case, code in statuses.items() if code not in (0, -3)}
    fact = {'passed': sorted(passed), 'skipped': sorted(skipped), 'failed': unexpected}
    (REPORTS / f'{name}.json').write_text(json.dumps(fact, indent=2) + '\n')
    if passed != expected or unexpected or skipped:
        retain_device_health(name + '-')
        raise RuntimeError(f'{name}: required cases did not all pass; see retained transcript')
    if 'INSTRUMENTATION_CODE: -1' not in output:
        retain_device_health(name + '-')
        raise RuntimeError(f'{name}: runner did not finish successfully')
    print(f'{name}: passed {len(passed)} cases; explicitly ignored {len(skipped)} cases', flush=True)


def stop():
    """Terminate only this disposable package; never clear storage or reinstall to hide a failure."""
    adb('shell', 'am', 'force-stop', APP)
    if adb('shell', f'pidof {APP} || true').strip():
        raise RuntimeError('Fixture process survived force-stop')
    disable_background_entries()


def install(role):
    """Both app generations use the same package and signer, and every update is an ordinary -r install."""
    for name in ('app', 'test'):
        try:
            adb('install', '-r', '-t', str(Path('build/mdk-pair') / role / f'{name}.apk'), timeout=180)
        except (subprocess.TimeoutExpired, subprocess.CalledProcessError) as error:
            retain_command_failure(f'install-{role}-{name}', error)
            raise
    disable_background_entries()


def disable_background_entries():
    """Reassert fixture ownership after production WorkManager initialization and before native instrumentation."""
    for component in ('androidx.work.impl.background.systemjob.SystemJobService',
                      'dev.ipf.whitenoise.android.notifications.BackgroundConnectionBootReceiver'):
        # disable-user is a package state; PackageManager rejects it for individual components.
        output = adb('shell', 'pm', 'disable', '--user', '0', APP + '/' + component)
        if not output.strip().endswith('new state: disabled'):
            raise RuntimeError(f'Fixture background component {component} was not disabled')


def verify_fixture_transports(servers, phase):
    """Require both device-to-host mappings so a lost adb transport cannot masquerade as a native failure."""
    expected = {f'tcp:{server.server_address[1]}' for server in servers}
    observed = {tuple(line.split()[-2:]) for line in adb('reverse', '--list').splitlines()}
    available = sorted(port for port in expected if (port, port) in observed)
    (REPORTS / f'{phase}-fixture-transports.json').write_text(
        json.dumps({'expected': sorted(expected), 'available': available}, indent=2) + '\n')
    if set(available) != expected:
        raise RuntimeError(f'{phase}: fixture relay/blob reverse transport unavailable')


def start_fixture_services(servers, started_servers):
    """Restart adbd as root before creating any fixture mapping; root transitions discard reverse listeners."""
    root_response = adb('root').strip()
    adb('wait-for-device')
    uid = adb('shell', 'id', '-u').strip()
    (REPORTS / 'fixture-root.json').write_text(
        json.dumps({'response': root_response, 'uid': uid}, indent=2) + '\n')
    if uid != '0':
        raise RuntimeError('Rootable disposable emulator required before fixture setup')
    for server in servers:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        started_servers.append(server)
        port = server.server_address[1]
        adb('reverse', '--no-rebind', f'tcp:{port}', f'tcp:{port}')
    verify_fixture_transports(servers, 'initial')


def fixture_package_uid():
    """Resolve only the isolated primary-user package, never a prefix-matching test or personal app."""
    output = adb('shell', 'cmd', 'package', 'list', 'packages', '-U', '--user', '0', APP)
    matches = re.findall(r'^package:' + re.escape(APP) + r' uid:(\d+)$', output, re.MULTILINE)
    if len(matches) != 1 or not 10000 <= int(matches[0]) < 20000:
        raise RuntimeError('Isolated fixture application UID unavailable')
    return matches[0]


def fixture_network_rules(uid):
    """Keep reverse-mapped loopback services reachable while forbidding all public IPv4 and IPv6 traffic."""
    return [(binary, ('OUTPUT', '-m', 'owner', '--uid-owner', uid, '!', '-d', loopback, '-j', 'REJECT'))
            for binary, loopback in (('iptables', '127.0.0.0/8'), ('ip6tables', '::1/128'))]


def verify_fixture_network_isolation(uid):
    """Fail closed if the in-place update changed UID or either kernel egress rule is missing."""
    if fixture_package_uid() != uid:
        raise RuntimeError('Fixture UID changed after network isolation')
    for binary, rule in fixture_network_rules(uid):
        adb('shell', binary, '-C', *rule)


def isolate_fixture_public_network():
    """After baseline avatar seeding, deny refetch for this disposable emulator app without changing native policy."""
    if os.environ.get('GITHUB_ACTIONS') != 'true' or adb('shell', 'getprop', 'ro.kernel.qemu').strip() != '1':
        raise RuntimeError('Hosted disposable emulator required for network isolation')
    if adb('shell', 'am', 'get-current-user').strip() != '0' or adb('shell', 'id', '-u').strip() != '0':
        raise RuntimeError('Rooted primary-user fixture required for network isolation')
    uid = fixture_package_uid()
    for binary, rule in fixture_network_rules(uid):
        adb('shell', binary, '-I', *rule)
    verify_fixture_network_isolation(uid)
    evidence = {'uid': uid, 'ipv4': 'deny except 127.0.0.0/8', 'ipv6': 'deny except ::1/128'}
    (REPORTS / 'public-network-isolation.json').write_text(json.dumps(evidence, indent=2) + '\n')
    return uid


def usable_chat(name, *, consent_settled=False):
    """Observe production MainActivity after real bootstrap, then open retained synthetic conversation history."""
    print(f'{name}: opening retained conversation through MainActivity', flush=True)
    adb('shell', 'pm', 'grant', APP, 'android.permission.POST_NOTIFICATIONS')
    adb('shell', 'am', 'start', '-W', '-n', APP + '/dev.ipf.whitenoise.android.MainActivity')
    deadline = time.monotonic() + 120
    opened = False
    recovered_wrong_chat = False
    xml = ''
    while time.monotonic() < deadline:
        try:
            adb('shell', 'rm -f /sdcard/qualification-window.xml && uiautomator dump /sdcard/qualification-window.xml')
            xml = adb('shell', 'cat', '/sdcard/qualification-window.xml')
            nodes = list(ET.fromstring(xml).iter('node'))
        except (subprocess.CalledProcessError, ET.ParseError):
            # UIAutomator may temporarily find no idle window during bootstrap.
            time.sleep(2)
            continue
        conversation = any(n.get('resource-id', '').endswith('composer-pill-surface') for n in nodes)
        chat_list = any(n.get('resource-id', '').endswith('chats.scope.chats') for n in nodes)
        consent = any((n.get('text') or '').casefold() == 'help improve white noise' for n in nodes)
        if consent and consent_settled:
            (REPORTS / f'{name}-window.xml').write_text(xml)
            raise RuntimeError(f'{name}: startup prompted despite settled diagnostic choices')
        if conversation and not chat_list and not consent and not recovered_wrong_chat:
            title = next((n.get('text') for n in nodes
                          if n.get('resource-id', '').endswith('conversation.header.name') and n.get('text')), None)
            if title and title != RETAINED_CHAT:
                # MainActivity can restore a different chat, or list rows can move before the tap.
                print(f'{name}: a different chat is open; retrying from the chat list', flush=True)
                adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
                opened = False
                recovered_wrong_chat = True
                time.sleep(2)
                continue
        for node in nodes:
            text = node.get('text', '')
            if 'Retained qualification history' in text and conversation and not chat_list:
                (REPORTS / f'{name}-window.xml').write_text(xml)
                (REPORTS / f'{name}.png').write_bytes(adb('exec-out', 'screencap', '-p', binary=True))
                print(f'{name}: retained conversation ready', flush=True)
                return
            close_consent = (consent and node.get('content-desc') == 'Close' and node.get('enabled') == 'true')
            open_chat = (chat_list and not conversation and not consent
                         and text == RETAINED_CHAT and not opened)
            if close_consent or open_chat:
                bounds = list(map(int, re.findall(r'\d+', node.get('bounds', ''))))
                if len(bounds) != 4:
                    raise RuntimeError('Conversation bounds unavailable')
                adb('shell', 'input', 'tap', str((bounds[0] + bounds[2]) // 2), str((bounds[1] + bounds[3]) // 2))
                if not consent:
                    opened = True
                break
        time.sleep(2)
    (REPORTS / f'{name}-window.xml').write_text(xml)
    (REPORTS / f'{name}.png').write_bytes(adb('exec-out', 'screencap', '-p', binary=True))
    raise RuntimeError(f'{name}: retained conversation did not become usable')


def verify_audit_startup(name, audit_choice):
    """Use the production readiness marker for the current MainActivity process."""
    pid = adb('shell', 'pidof', APP).strip()
    if not pid.isdecimal():
        raise RuntimeError(f'{name}: MainActivity process unavailable')
    logs = adb('logcat', '-d', f'--pid={pid}', '-s', 'WhiteNoiseAudit:I')
    ready = 'WHITENOISE_AUDIT_READY_V1 ' in logs
    if ready != (audit_choice == 'enabled'):
        raise RuntimeError(f'{name}: unexpected audit upload readiness for {audit_choice}')
    (REPORTS / f'{name}-audit.json').write_text(json.dumps({'audit_choice': audit_choice, 'upload_ready': ready}) + '\n')


def post_upgrade_campaigns(ports, blob, facts):
    """Keep pending-upload failure separate from recovery of the already-qualified original receiver file."""
    if facts['phases'].get('cold_restart') != 'passed':
        raise RuntimeError('Post-upgrade campaigns require the retained cold-restart fixture')
    try:
        stop()
        instrument('pending-promotion', UPGRADE, {'retainedAccountHistoryAndMedia'},
                   (*ports, '-e', 'qualificationPhase', 'promote'))
        facts['phases']['pending_promotion'] = 'passed'
        stop()
        instrument('promoted-cold-read', UPGRADE, {'retainedAccountHistoryAndMedia'},
                   (*ports, '-e', 'qualificationPhase', 'promoted-cold'))
        facts['phases']['promoted_cold_restart'] = 'passed'
    except (RuntimeError, subprocess.SubprocessError) as error:
        facts['phases']['pending_promotion_campaign'] = type(error).__name__ + ': ' + str(error)
    # This is the receiver's original 16 MiB file. Pending-upload promotion concerns the sender's separate body.
    try:
        blob.acquisition_unavailable.clear()
        for damage in ('corrupt', 'lost'):
            stop()
            instrument('media-' + damage, UPGRADE, {'retainedAccountHistoryAndMedia'},
                       (*ports, '-e', 'qualificationPhase', damage))
            facts['phases']['media_' + damage + '_recovery'] = 'passed'
    except (RuntimeError, subprocess.SubprocessError) as error:
        facts['phases']['media_recovery_campaign'] = type(error).__name__ + ': ' + str(error)


def main():
    """Keep upgrade phases dependent, but finish both independent recovery modes even if migration fails."""
    if os.environ.get('GITHUB_ACTIONS') != 'true' or adb('shell', 'getprop', 'ro.kernel.qemu').strip() != '1':
        raise RuntimeError('Hosted disposable emulator required')
    if adb('shell', 'am', 'get-current-user').strip() != '0':
        raise RuntimeError('The disposable emulator must use its primary user')
    if APP in adb('shell', 'pm', 'list', 'packages', APP):
        raise RuntimeError('A fresh isolated fixture package is required')
    REPORTS.mkdir(parents=True, exist_ok=True)
    private = Path(os.environ['RUNNER_TEMP']) / 'mdk-qualification-private'
    private.mkdir(mode=0o700)
    relay = FixtureRelay()
    blob = FixtureServer(private / 'blob')
    facts = {'source': os.environ['GITHUB_SHA'], 'device': 'emulator-5554',
             'api': adb('shell', 'getprop', 'ro.build.version.sdk').strip(),
             'abi': adb('shell', 'getprop', 'ro.product.cpu.abi').strip(),
             'package': APP, 'exact_signed_preview_qualified': False, 'phases': {}}
    audit_choice = os.environ.get('QUALIFICATION_AUDIT_CHOICE', 'enabled')
    if audit_choice not in {'enabled', 'declined'}:
        raise ValueError('Unsupported audit qualification choice')
    facts['audit_choice'] = audit_choice
    audit_arguments = ('-e', 'qualificationAuditChoice', audit_choice)
    ports = (*audit_arguments, '-e', 'relayPort', str(relay.port), '-e', 'blobPort', str(blob.server_port),
             '-e', 'fileStoreBaseline', 'true')
    started_servers = []
    isolated_uid = None
    try:
        try:
            start_fixture_services((relay, blob), started_servers)
        except (RuntimeError, subprocess.SubprocessError) as error:
            facts['phases']['fixture_setup'] = type(error).__name__ + ': ' + str(error)
            raise
        try:
            install('baseline')
            instrument('baseline-seed', UPGRADE, {'retainedAccountHistoryAndMedia'},
                       (*ports, '-e', 'qualificationPhase', 'seed'))
            stop()
            # Preserve the original encrypted synthetic root on the runner, never rewrite or restore migration rows.
            backup = adb('exec-out', 'run-as', APP, 'tar', '-cf', '-', 'files', binary=True)
            (private / 'baseline-root.tar').write_bytes(backup)
            facts['baseline_root_sha256'] = hashlib.sha256(backup).hexdigest()
            usable_chat('baseline-ready', consent_settled=True)
            verify_audit_startup('baseline-ready', audit_choice)
            stop()
            facts['phases']['baseline'] = 'passed'
            blob.acquisition_unavailable.set()
            install('candidate')
            # MDK correctly requires public HTTPS for avatars. Block this app's public egress after seeding
            # so neither native instrumentation nor normal MainActivity can hide migration loss with a refetch.
            isolated_uid = isolate_fixture_public_network()
            # Current master already uses retained attachment files. The byte-pinned 0113 fault hooks
            # belong to the older SQL-body upgrade; they cannot run against this different library.
            verify_fixture_transports((relay, blob), 'before-upgrade')
            usable_chat('upgrade-ready', consent_settled=True)
            verify_audit_startup('upgrade-ready', audit_choice)
            stop()
            instrument('upgrade-read', UPGRADE, {'retainedAccountHistoryAndMedia'},
                       (*ports, '-e', 'qualificationPhase', 'upgrade'))
            facts['phases']['upgrade'] = 'passed'
            stop()
            instrument('key-migration', KEY_MIGRATION, {'migratedAccountsPreserveRetentionAndSalts'}, ports)
            facts['phases']['key_migration'] = 'passed'
            stop()
            usable_chat('cold-ready', consent_settled=True)
            verify_audit_startup('cold-ready', audit_choice)
            stop()
            instrument('cold-read', UPGRADE, {'retainedAccountHistoryAndMedia'},
                       (*ports, '-e', 'qualificationPhase', 'cold'))
            verify_fixture_network_isolation(isolated_uid)
            facts['phases']['cold_restart'] = 'passed'
            stop()
            instrument('key-migration-cold', KEY_MIGRATION, {'migratedAccountsPreserveRetentionAndSalts'}, ports)
            facts['phases']['key_migration_cold'] = 'passed'
        except (RuntimeError, subprocess.SubprocessError) as error:
            facts['phases']['upgrade_campaign'] = type(error).__name__ + ': ' + str(error)
        # Keep independent receiver recovery evidence even if pending-upload promotion fails.
        if facts['phases'].get('cold_restart') == 'passed':
            post_upgrade_campaigns(ports, blob, facts)
        # Separate generated roots in the maintained recovery fixture do not depend on upgrade success.
        # A failed seed never reached the network block above. Recovery must not pass through public servers.
        try:
            install('candidate')
            if isolated_uid is None:
                isolate_fixture_public_network()
            else:
                verify_fixture_network_isolation(isolated_uid)
        except (RuntimeError, subprocess.SubprocessError) as error:
            facts['phases']['recovery_setup'] = type(error).__name__ + ': ' + str(error)
        else:
            try:
                stop()
                blob.acquisition_unavailable.clear()
                instrument('stale-upload-retry', UPGRADE, {'retainedAccountHistoryAndMedia'},
                           (*ports, '-e', 'qualificationPhase', 'stale-upload-retry'))
                facts['phases']['stale_upload_retry'] = 'passed'
            except (RuntimeError, subprocess.SubprocessError) as error:
                facts['phases']['stale_upload_retry'] = type(error).__name__ + ': ' + str(error)
            for comparison in ('refuse', 'ignore'):
                try:
                    stop()
                    instrument('recovery-' + comparison, RECOVERY, RECOVERY_CASES,
                               (*audit_arguments, '-e', 'comparison', comparison))
                    facts['phases']['recovery_' + comparison] = 'passed'
                except (RuntimeError, subprocess.SubprocessError) as error:
                    facts['phases']['recovery_' + comparison] = type(error).__name__ + ': ' + str(error)
    finally:
        (REPORTS / 'qualification.json').write_text(json.dumps(facts, indent=2) + '\n')
        if any(value != 'passed' for value in facts['phases'].values()):
            retain_device_health()
        for server in (relay, blob):
            # BaseServer.shutdown waits forever if serve_forever never started.
            if server in started_servers:
                server.shutdown()
            server.server_close()
    required = {'baseline', 'upgrade', 'cold_restart', 'pending_promotion', 'promoted_cold_restart',
                'key_migration', 'key_migration_cold',
                'recovery_refuse', 'recovery_ignore',
                'media_corrupt_recovery', 'media_lost_recovery', 'stale_upload_retry'}
    if set(facts['phases']) != required or any(value != 'passed' for value in facts['phases'].values()):
        raise SystemExit('Qualification failed; retained reports distinguish failed and unexecuted phases')


if __name__ == '__main__':
    main()
