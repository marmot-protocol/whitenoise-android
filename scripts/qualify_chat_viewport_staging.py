"""Smoke the two unchanged staging APKs on the isolated hosted Android emulator."""

import json
from pathlib import Path
import subprocess
import time
import xml.etree.ElementTree as ET

from qualify_signed_preview import PreviewUi, adb, sha

APP = 'dev.ipf.whitenoise.android.staging'
ACTIVITY = f'{APP}/dev.ipf.whitenoise.android.MainActivity'
REPORTS = Path('build/chat-viewport-retention')
APKS = Path('build/chat-viewport-apks')
GROUP = 'Viewport Smoke'
MESSAGE = 'Retained marker'


class StagingUi(PreviewUi):
    def snapshot(self):
        # Android can replace the accessibility root mid-transition. Never reuse an earlier window.
        for _ in range(8):
            try:
                adb('shell', 'rm', '-f', '/sdcard/pr3371-preview.xml', timeout=10)
                return super().snapshot()
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired, ET.ParseError):
                time.sleep(2)
        raise RuntimeError('No fresh accessibility window after the transition')

    def record(self, name):
        (REPORTS / f'{name}.png').write_bytes(adb('exec-out', 'screencap', '-p', binary=True))

    def verify_chat(self, phase):
        self.click(GROUP, timeout=180)
        self.wait_for_marker(phase)

    def wait_for_marker(self, phase):
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            self.snapshot()
            if self.matches('Message') and self.matches(MESSAGE):
                self.record(phase)
                return
            if self.matches('Not now'):
                self.tap_node(self.matches('Not now')[0])
            time.sleep(2)
        raise RuntimeError(f'{phase}: saved message or composer missing from conversation')


def launch():
    adb('shell', 'am', 'start', '-n', ACTIVITY)


def install(apk, expected_build):
    adb('install', '-r', str(apk), timeout=180)
    info = adb('shell', 'dumpsys', 'package', APP)
    assert f'versionName={expected_build}\n' in info and 'versionCode=27 ' in info
    adb('shell', 'pm', 'grant', APP, 'android.permission.POST_NOTIFICATIONS')
    launch()


def main():
    assert adb('shell', 'getprop', 'ro.kernel.qemu').strip() == '1'
    assert 'arm64-v8a' in adb('shell', 'getprop', 'ro.product.cpu.abilist').strip().split(',')
    assert APP not in adb('shell', 'pm', 'list', 'packages', APP)
    REPORTS.mkdir(parents=True, exist_ok=True)
    baseline, candidate = [APKS / f'{name}.apk' for name in ('baseline', 'diagnostic')]
    facts = {'apk_sha256': [sha(baseline), sha(candidate)], 'phases': []}
    ui = StagingUi()
    try:
        install(baseline, '2026.11.17-staging-fb1d39e')
        ui.click(('Sign up', 'Sign Up'))
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            ui.snapshot()
            if any(node.get('class') == 'android.widget.EditText' for node in ui.nodes):
                break
            time.sleep(1)
        else:
            raise RuntimeError('Signup form did not open')
        ui.click(('Sign up', 'Sign Up'), last=True)
        ui.click(('New chat', 'New Chat'), timeout=120)
        ui.click('New Group')
        ui.click('Create without other members')
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            ui.snapshot()
            field = next((node for node in ui.nodes if node.get('class') == 'android.widget.EditText'), None)
            if field is not None:
                ui.tap_node(field)
                break
            time.sleep(1)
        else:
            raise RuntimeError('Group name field did not open')
        adb('shell', 'input', 'text', 'Viewport%sSmoke')
        adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
        ui.click('Create without other members')
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            ui.snapshot()
            if ui.matches('Not now'):
                ui.tap_node(ui.matches('Not now')[0])
            elif ui.matches('Message'):
                break
            time.sleep(2)
        else:
            raise RuntimeError('Synthetic group composer did not open')
        ui.click('Message')
        adb('shell', 'input', 'text', 'Retained%smarker')
        ui.click(('Send', 'Send message'))
        adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
        ui.wait_for_marker('baseline')
        facts['phases'].append('baseline')
        adb('shell', 'am', 'force-stop', APP)
        install(candidate, '2026.11.17-staging-66a11c6-startup-diagnostics')
        ui.verify_chat('upgrade')
        facts['phases'].append('upgrade')
        old_pid = adb('shell', 'pidof', APP).strip()
        adb('shell', 'am', 'force-stop', APP)
        assert not adb('shell', f'pidof {APP} || true').strip()
        launch()
        ui.verify_chat('cold-restart')
        new_pid = adb('shell', 'pidof', APP).strip()
        assert old_pid and new_pid and old_pid != new_pid
        facts['phases'].append('cold-restart')
        print(json.dumps(facts))
    finally:
        (REPORTS / 'result.json').write_text(json.dumps(facts, indent=2) + '\n')
        try:
            ui.record('last-window')
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass


if __name__ == '__main__':
    main()
