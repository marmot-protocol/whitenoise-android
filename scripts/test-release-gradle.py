#!/usr/bin/env python3
"""Resolve release task graphs with disposable signing inputs; never run tasks."""
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent


def verify_compile_task_timings_forced_timeout():
    """Verify a forced timeout under compile-task-timings.init.gradle retains the active task's start record."""
    with tempfile.TemporaryDirectory() as directory:
        project_dir = Path(directory)
        (project_dir / 'settings.gradle').write_text("rootProject.name = 'timings-timeout-fixture'\n")
        marker = project_dir / 'hang.started'
        (project_dir / 'build.gradle').write_text(
            f"""tasks.register('hang') {{
    doLast {{
        new File({json.dumps(str(marker))}).text = 'started'
        Thread.sleep(60_000L)
    }}
}}
"""
        )
        timings_path = project_dir / 'app/build/reports/unit-test-diagnostics/task-timings.jsonl'
        proc = subprocess.Popen(
            [
                str(ROOT / 'gradlew'),
                '-p', str(project_dir),
                ':hang',
                '-I', str(ROOT / 'scripts/compile-task-timings.init.gradle'),
                '--no-configuration-cache',
                '--no-daemon',
                '--console=plain',
            ],
            cwd=ROOT,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        try:
            deadline = time.monotonic() + 60.0
            while not marker.exists():
                if proc.poll() is not None:
                    out = proc.stdout.read() if proc.stdout else ''
                    raise AssertionError(f':hang exited before starting (rc={proc.returncode}):\n{out}')
                if time.monotonic() > deadline:
                    raise AssertionError(':hang never started within 60s')
                time.sleep(0.1)
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=10)
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait(timeout=10)
        assert timings_path.is_file(), f'missing {timings_path}'
        records = [json.loads(line) for line in timings_path.read_text(encoding='utf-8').splitlines() if line.strip()]
        start_records = [r for r in records if r.get('event') == 'start' and r.get('task') == ':hang']
        finish_records = [r for r in records if r.get('event') == 'finish' and r.get('task') == ':hang']
        assert len(start_records) == 1, f'expected one :hang start record, got {records}'
        assert not finish_records, f'expected no :hang finish record after forced timeout, got {records}'
        print('PASS: compile-task-timings forced timeout retains :hang start record', flush=True)


def verify_utc_build_date_invalidates_configuration_cache():
    """Verify warm configuration cache reuses within a UTC day and invalidates on a UTC day change."""
    with tempfile.TemporaryDirectory() as directory:
        temporary = Path(directory)
        init = temporary / 'assert-apk-date.gradle'
        init.write_text('''gradle.beforeProject { project ->
    if (project.path != ':app') return
    project.pluginManager.withPlugin('com.android.application') {
        def recorded = []
        def components = project.extensions.getByName('androidComponents')
        components.onVariants(components.selector().withName('stagingZapstoreRelease')) { variant ->
            variant.outputs.each { output -> recorded.add(output.outputFileName) }
        }
        project.tasks.register('printStagingApkNames') {
            def outputNames = recorded
            doLast {
                outputNames.each { prop -> println("APK_NAME=${prop.get()}") }
            }
        }
    }
}
''')
        base_env = dict(os.environ)
        base_env.pop('SOURCE_DATE_EPOCH', None)
        base_env.pop('WHITENOISE_TEST_UTC_BUILD_DATE_EPOCH', None)

        def run_with_epoch(epoch_str):
            env = dict(base_env, WHITENOISE_TEST_UTC_BUILD_DATE_EPOCH=epoch_str)
            result = subprocess.run(
                [
                    './gradlew',
                    ':app:printStagingApkNames',
                    '--no-daemon',
                    '--console=plain',
                    '--init-script', str(init),
                ],
                cwd=ROOT, env=env, capture_output=True, text=True, timeout=180,
            )
            output = result.stdout + result.stderr
            assert result.returncode == 0, output
            return output

        day1_start = run_with_epoch('1735430400')  # 2024-12-29T00:00:00Z
        assert '2024-12-29' in day1_start, day1_start
        day1_end = run_with_epoch('1735516799')  # 2024-12-29T23:59:59Z (same UTC day)
        assert 'Reusing configuration cache.' in day1_end and '2024-12-29' in day1_end, day1_end
        day2_start = run_with_epoch('1735516800')  # 2024-12-30T00:00:00Z (next UTC day)
        assert 'Reusing configuration cache.' not in day2_start, day2_start
        assert '2024-12-30' in day2_start and '2024-12-29' not in day2_start, day2_start

        # Real build tasks must ignore inherited SOURCE_DATE_EPOCH and fixture clock env vars.
        real_init = temporary / 'assert-real-apk-date.gradle'
        real_init.write_text('''gradle.beforeProject { project ->
    if (project.path != ':app') return
    project.pluginManager.withPlugin('com.android.application') {
        def recorded = []
        def components = project.extensions.getByName('androidComponents')
        components.onVariants(components.selector().withName('stagingZapstoreRelease')) { variant ->
            variant.outputs.each { output -> recorded.add(output.outputFileName) }
        }
        project.gradle.taskGraph.whenReady {
            recorded.each { prop -> println("REAL_APK_NAME=${prop.get()}") }
        }
    }
}
''')
        real_env = dict(
            base_env,
            SOURCE_DATE_EPOCH='1735430400',
            WHITENOISE_TEST_UTC_BUILD_DATE_EPOCH='1735430400',
        )
        utc_before = datetime.now(timezone.utc).strftime('%Y-%m-%d')
        real_result = subprocess.run(
            [
                './gradlew',
                ':app:assembleStagingZapstoreRelease',
                '--dry-run',
                '--no-daemon',
                '--console=plain',
                '--init-script', str(real_init),
            ],
            cwd=ROOT, env=real_env, capture_output=True, text=True, timeout=180,
        )
        utc_after = datetime.now(timezone.utc).strftime('%Y-%m-%d')
        real_output = real_result.stdout + real_result.stderr
        assert real_result.returncode == 0, real_output
        assert '2024-12-29' not in real_output, real_output
        assert f'REAL_APK_NAME=' in real_output and (utc_before in real_output or utc_after in real_output), real_output
        print('PASS: UTC build date reuses warm configuration cache same-day, invalidates across UTC days, and ignores overrides on real builds', flush=True)


def main():
    """Assert the application build's signing and task-isolation contracts without packaging."""
    with tempfile.TemporaryDirectory() as directory:
        temporary = Path(directory)
        keystore = temporary / 'fixture.keystore'
        keystore.touch()  # Configuration only: no packaging or signing runs.
        env = dict(os.environ)
        for prefix, alias in (('PRODUCTION', 'direct-fixture'), ('PLAY_UPLOAD', 'upload-fixture')):
            for suffix, value in (('KEYSTORE_PATH', str(keystore)), ('KEYSTORE_PASSWORD', 'fixture'),
                                  ('KEY_ALIAS', alias), ('KEY_PASSWORD', 'fixture')):
                env[f'WHITENOISE_{prefix}_{suffix}'] = value
        init = temporary / 'assert-signing.gradle'
        init.write_text('''gradle.taskGraph.whenReady {
    // Init scripts also run for buildSrc/included builds; only the main build owns :app.
    if (gradle.parent != null) return
    def app = gradle.rootProject.project(':app')
    // Graph-ready listeners run under Gradle project-state locks; resolve producer dependencies here.
    // Both JNI folder consumption and native packaging must wait for verified decoder outputs.
    def decoderProducer = app.tasks.named('prepareNativeMediaDecoder').get()
    ['Zapstore', 'Play'].each { flavor ->
        ['JniLibFolders', 'NativeLibs'].each { suffix ->
            def consumer = app.tasks.named("mergeDev${flavor}Debug${suffix}").get()
            assert consumer.taskDependencies.getDependencies(consumer).contains(decoderProducer) :
                "Missing decoder producer dependency for ${consumer.path}"
        }
    }
    def bundleMode = app.findProperty('whitenoise.playBundle') == 'true'
    def android = app.extensions.getByName('android')
    assert android.splits.abi.enable == !bundleMode : 'Wrong ABI split configuration'
    assert android.bundle.language.enableSplit == false :'Play bundle splits languages the in-app picker selects'
    def expectedAlias = bundleMode ? 'upload-fixture' : 'direct-fixture'
    assert android.productFlavors.getByName('production').signingConfig.keyAlias == expectedAlias :
        'Unexpected signing key: run in a checkout without local signing overrides'
    println('Verified decoder producer dependencies and release signing assertions.')
}
''')
        cases = [
            ([':app:bundleProductionPlayRelease', '-Pwhitenoise.playBundle=true'], None),
            (['clean', ':app:bundleProdPlayRel', '-Pwhitenoise.playBundle=true'], None),
            ([':app:bundleProductionPlayRelease'], 'require -Pwhitenoise.playBundle=true'),
            ([':app:bundleProdPlayRel'], 'require -Pwhitenoise.playBundle=true'),
            ([':app:assembleProductionZapstoreRelease'], None),
            ([':app:packageProductionPlayRelease', '-Pwhitenoise.playBundle=true'], 'cannot package APKs'),
            ([':app:bundleProductionPlayRelease', ':app:assembleProductionPlayRelease',
              '-Pwhitenoise.playBundle=true'], 'cannot package APKs'),
        ]
        for arguments, expected_error in cases:
            result = subprocess.run(
                ['./gradlew', *arguments, '--dry-run', '--console=plain', '--init-script', str(init)],
                cwd=ROOT, env=env, capture_output=True, text=True, timeout=180)
            output = result.stdout + result.stderr
            if expected_error:
                assert result.returncode != 0 and expected_error in output, output
            else:
                assertions_ran = 'Verified decoder producer dependencies and release signing assertions.' in output
                assert result.returncode == 0 and assertions_ran, output
            print('PASS:', ' '.join(arguments), flush=True)
    verify_compile_task_timings_forced_timeout()
    verify_utc_build_date_invalidates_configuration_cache()


if __name__ == '__main__':
    main()
