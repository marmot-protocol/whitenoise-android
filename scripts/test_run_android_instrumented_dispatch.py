"""Behavioral tests for explicitly dispatched Android instrumented suites."""
import os
import pathlib
import importlib.util
import subprocess
import sys
import xml.etree.ElementTree as ET
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]


class InstrumentedDispatchTest(unittest.TestCase):
    """The dispatcher keeps bounded PR smoke, full post-merge and opt-in suites distinct."""

    def run_dispatch(self, *args, fail_app=False, fail_required=False, env=None):
        """Run the dispatcher against stub Gradle, opt-in suites and required-case checker."""
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            (root / "scripts").mkdir()
            (root / "config").mkdir()
            (root / "config/instrumented-required-cases.txt").write_text(
                (ROOT / "config/instrumented-required-cases.txt").read_text()
            )
            (root / "config/mdk-adoption-required-cases.txt").write_text(
                (ROOT / "config/mdk-adoption-required-cases.txt").read_text()
            )
            (root / "config/range-selection-required-cases.txt").write_text(
                (ROOT / "config/range-selection-required-cases.txt").read_text()
            )
            gradle = root / "gradlew"
            failure = 'case "$*" in *:app:connected*) exit 23;; esac\n' if fail_app else ''
            gradle.write_text('#!/bin/sh\n' + failure + 'printf "%s\\n" "$*"\n')
            gradle.chmod(0o755)
            for name in ("run-review-demo-e2e.sh", "run-document-provider-matrix.sh", "run-outbound-share-contract.sh", "install-outbound-share-fixture.sh"):
                script = root / "scripts" / name
                script.write_text(f"#!/bin/sh\nprintf '{name}'\n")
                script.chmod(0o755)
            checker = root / "scripts" / "check_instrumented_required_cases.py"
            checker.write_text(
                "import sys\n"
                "print('required-cases ' + ' '.join(sys.argv[1:]))\n"
                "if '--required' in sys.argv: print(open(sys.argv[sys.argv.index('--required') + 1]).read())\n"
                f"sys.exit({29 if fail_required else 0})\n"
            )
            result = subprocess.run(
                ["bash", str(ROOT / "scripts/run-android-instrumented-tests.sh"), *args],
                cwd=root, text=True, capture_output=True, check=True,
                env={**os.environ, **(env or {})},
            )
            return result.stdout

    def test_startup_trace_and_range_selection_cannot_mix(self):
        """Both selected lanes fail before either producer runs."""
        for api in ("30", "36"):
            with self.subTest(api=api), self.assertRaises(subprocess.CalledProcessError):
                self.run_dispatch("workflow_dispatch", *(["false"] * 3), "true", "false", "false", "true", api, "true")

    def test_range_selection_dispatch_uses_one_class_and_requires_its_execution(self):
        """The real-window regression runs alone and cannot turn green from a skip or a missing result."""
        flags = ["false"] * 6 + ["false", "30", "true"]
        output = self.run_dispatch("workflow_dispatch", *flags)
        self.assertIn("RunnerArguments.class=dev.ipf.whitenoise.android.ui.conversation.ConversationDragSelectionPopupAndroidTest", output)
        self.assertIn("--required config/range-selection-required-cases.txt", output)
        self.assertNotIn(":cryptoBenchmark:", output)
        self.assertNotIn("install-outbound-share-fixture", output)
        for options in ({"fail_app": True}, {"fail_required": True}):
            with self.subTest(options=options), self.assertRaises(subprocess.CalledProcessError):
                self.run_dispatch("workflow_dispatch", *flags, **options)
        for index in range(6):
            overlap = list(flags)
            overlap[index] = "true"
            with self.subTest(overlap=index), self.assertRaises(subprocess.CalledProcessError):
                self.run_dispatch("workflow_dispatch", *overlap)

    def test_mdk_adoption_explicitly_enables_diagnostics_and_requires_native_cases(self):
        output = self.run_dispatch("workflow_dispatch", "false", "false", "false", "false", "false", "true")
        self.assertIn("-PstartupDiagnostics=true", output)
        self.assertIn("MdkAdoptionDeviceAcceptance", output)
        self.assertIn("--required config/mdk-adoption-required-cases.txt", output)
        self.assertNotIn("notAnnotation", output)
        self.assertNotIn("install-outbound-share-fixture", output)
        self.assertNotIn(":cryptoBenchmark:", output)
        for options in ({"fail_app": True}, {"fail_required": True}):
            with self.subTest(options=options), self.assertRaises(subprocess.CalledProcessError):
                self.run_dispatch("workflow_dispatch", "false", "false", "false", "false", "false", "true", **options)

    def test_mdk_adoption_rejects_other_focused_suites(self):
        for index in range(5):
            flags = ["false"] * 5
            flags[index] = "true"
            with self.subTest(index=index), self.assertRaises(subprocess.CalledProcessError):
                self.run_dispatch("workflow_dispatch", *flags, "true")

    def test_mdk_diagnostics_never_enable_from_a_pull_request_flag(self):
        output = self.run_dispatch("pull_request", "false", "false", "false", "false", "false", "true")
        self.assertNotIn("startupDiagnostics", output)
        self.assertIn("PullRequestDeviceSmoke", output)

    def test_media_sandbox_dispatch_is_focused_and_requires_every_case(self):
        output = self.run_dispatch("workflow_dispatch", "false", "false", "false", "true")
        self.assertIn("media.sandbox.MediaContainmentAcceptance", output)
        self.assertNotIn("RunnerArguments.class=", output)
        self.assertIn("required-cases", output)
        self.assertNotIn(":cryptoBenchmark:", output)
        self.assertNotIn("PullRequestDeviceSmoke", output)
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_dispatch("workflow_dispatch", "false", "false", "false", "true", fail_required=True)

    def test_native_sandbox_player_and_corpus_are_selected_and_required(self):
        """Native sandbox player and corpus are selected and required."""
        directory = ROOT / "app/src/androidTest/java/dev/ipf/whitenoise/android/media/sandbox"
        methods = {
            "NativeMediaSandboxDeviceTest": (
                "installerCoversExistingAndNewJavaAndNativeThreads",
                "clone3IsDeniedOrThePlatformTerminatesItsDedicatedWorker",
                "blockedNativeReadEndsWithObservedOsProcessDisappearance"),
            "IsolatedAttachmentPlayerDeviceTest": (
                "pausedSeekingSpeedPauseAndRepeatUseRealRawPlayback",
                "pixelCopyBufferOutlivesTimedOutRequestUntilItsCallback",
                "tinyRawSonicEosProducesNonzeroPcmAndDrainsTheUnityDeviceAtQuarterSpeed",
                "quarterSpeedRawPcmRefillsAfterAnInteriorUnderrunWithoutResettingTheMediaClock"),
            "MediaAvNativeCorpusDeviceTest": (
                "commonVideoFormatsReturnRedPixelsFromFreshRestrictedWorkers",
                "commonAudioFormatsReturnFiniteWaveformsAndDurations",
                "resolutionAndPixelFormatChangeKeepsPlaybackAndRetiresCleanly",
                "shortAudioReserveYieldsAndPreservesEveryVideoFrame",
                "silentAudioReturnsNoWaveformFromFreshRestrictedWorker"),
            "AutomaticAvPairDeviceTest": (
                "sameDomainPostersAndWaveformsUseFewerFullyRetiredWorkers",
                "unrelatedFilesNeverShareAnAutomaticWorker",
                "anOrdinaryProbeBetweenTwoMatchingFilesIsServedInItsTurn"),
        }
        focused = self.run_dispatch("workflow_dispatch", "false", "false", "false", "true")
        for name, names in methods.items():
            source = (directory / (name + ".kt")).read_text()
            self.assertIn("@MediaContainmentAcceptance", source)
            self.assertIn("@PullRequestDeviceSmoke", source)
            for method in names:
                self.assertIn("fun " + method + "()", source)
                case = "dev.ipf.whitenoise.android.media.sandbox." + name + "#" + method
                self.assertIn(case, focused)
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_dispatch("workflow_dispatch", "false", "false", "false", "true", fail_app=True)
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_dispatch("workflow_dispatch", "false", "false", "false", "true", fail_required=True)

    def test_production_performance_stays_required_without_joining_pr_smoke(self):
        """Actual source annotations and consumed selectors keep expensive measurements in qualification lanes."""
        name = "MediaAvPerformanceDeviceTest"
        case = "dev.ipf.whitenoise.android.media.sandbox." + name + "#measureProductionCostsOnUnchangedCorpus"
        directory = ROOT / "app/src/androidTest/java/dev/ipf/whitenoise/android/media/sandbox"
        source = (directory / (name + ".kt")).read_text()
        self.assertIn("@MediaContainmentAcceptance", source)
        self.assertNotIn("@PullRequestDeviceSmoke", source)
        self.assertNotIn("@ManualDeviceFixture", source)
        smoke = self.run_dispatch("pull_request")
        self.assertIn("RunnerArguments.annotation=dev.ipf.whitenoise.android.PullRequestDeviceSmoke", smoke)
        self.assertNotIn(case, smoke)
        for api in ("30", "36"):
            focused = self.run_dispatch("workflow_dispatch", "false", "false", "false", "true",
                                        "false", "false", "false", api)
            annotation = "dev.ipf.whitenoise.android.media.sandbox.MediaContainmentAcceptance"
            self.assertIn("RunnerArguments.annotation=" + annotation, focused)
            self.assertIn(case, focused)
        # The AV producer keeps this exact raw method required while selecting its three methods by annotation.
        spec = importlib.util.spec_from_file_location("hosted_av_selection", ROOT / "scripts/hosted-startup-trace.py")
        trace = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(trace)
        for api in ("30", "36"):
            _, command, required = trace.selection("av", api)
            self.assertEqual(case, required)
            self.assertIn('-Pandroid.testInstrumentationRunnerArguments.annotation=' + trace.AV_ANNOTATION, command)
            self.assertFalse(any(value.startswith('-Pandroid.testInstrumentationRunnerArguments.class=')
                                 for value in command))

    def test_streaming_trace_modes_keep_ring_buffer_flush_and_bounded_capture(self):
        """Actual mode selectors retain bounded streaming and explicit producer flush."""
        spec = importlib.util.spec_from_file_location("hosted_streaming_trace", ROOT / "scripts/hosted-startup-trace.py")
        trace = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(trace)
        for mode, api in (("healthy", "30"), ("av", "30"), ("av", "36")):
            with self.subTest(mode=mode, api=api):
                config, command, required = trace.selection(mode, api)
                self.assertIn("buffers { size_kb: 65536 fill_policy: RING_BUFFER }", config)
                self.assertIn("write_into_file: true", config)
                self.assertIn("file_write_period_ms: 1000", config)
                self.assertEqual(1, config.count("flush_period_ms: 1000"))
                self.assertIn("max_file_size_bytes: 134217728", config)
                self.assertIn("duration_ms: " + ("600000" if mode == "av" else "120000"), config)
                if mode == "av":
                    self.assertIn("proc_stats_poll_ms: 100", config)
                    self.assertIn("-Pandroid.testInstrumentationRunnerArguments.annotation=" + trace.AV_ANNOTATION, command)
                    self.assertEqual(trace.AV_CASE, required)
                else:
                    self.assertEqual(trace.LEGACY_CASE, required)

    def test_actual_checker_rejects_missing_or_skipped_selected_native_case(self):
        """Actual checker rejects missing or skipped selected native case."""
        for api in ("30", "36"):
            focused = self.run_dispatch("workflow_dispatch", "false", "false", "false", "true", "false", "false", "false", api)
            cases = [line for line in focused.splitlines() if line.startswith("dev.ipf.") and "#" in line]
            native = [line for line in cases if any("." + name + "#" in line for name in (
                "NativeMediaSandboxDeviceTest", "IsolatedAttachmentPlayerDeviceTest", "MediaAvNativeCorpusDeviceTest",
                "MediaAvPerformanceDeviceTest"))]
            self.assertEqual(13, len(native))
            for method in ("tinyRawSonicEosProducesNonzeroPcmAndDrainsTheUnityDeviceAtQuarterSpeed",
                           "quarterSpeedRawPcmRefillsAfterAnInteriorUnderrunWithoutResettingTheMediaClock",
                           "measureProductionCostsOnUnchangedCorpus",
                           "shortAudioReserveYieldsAndPreservesEveryVideoFrame",
                           "silentAudioReturnsNoWaveformFromFreshRestrictedWorker"):
                self.assertTrue(any(case.endswith("#" + method) for case in native))
            with tempfile.TemporaryDirectory() as temporary:
                root = pathlib.Path(temporary)
                required = root / "required.txt"
                required.write_text("\n".join(cases) + "\n")

                def run(missing=None, skipped=None):
                    """Invoke the real selected-case checker on task-owned fixture files and retain its result."""
                    suite = ET.Element("testsuite")
                    for case in cases:
                        if case == missing:
                            continue
                        classname, method = case.split("#")
                        entry = ET.SubElement(suite, "testcase", classname=classname, name=method)
                        if case == skipped:
                            ET.SubElement(entry, "skipped")
                    ET.ElementTree(suite).write(root / "results.xml")
                    return subprocess.run([sys.executable, str(ROOT / "scripts/check_instrumented_required_cases.py"),
                                           str(root), "--required", str(required)], capture_output=True, text=True)

                self.assertEqual(0, run().returncode)
                for case in native:
                    for condition in ("missing", "skipped"):
                        with self.subTest(case=case, condition=condition):
                            result = run(**{condition: case})
                            self.assertNotEqual(0, result.returncode)
                            self.assertIn(case, result.stderr)

    def test_baseline_is_required_in_focused_containment_and_excluded_from_pr_smoke(self):
        """Check real class annotations plus the dispatcher's actual required-case selection."""
        directory = ROOT / "app/src/androidTest/java/dev/ipf/whitenoise/android/media/sandbox"
        baseline = (directory / "MediaWorkerBaselineDeviceTest.kt").read_text()
        original = (directory / "IsolatedMediaDecoderDeviceTest.kt").read_text()
        self.assertIn("@MediaContainmentAcceptance", baseline)
        self.assertNotIn("@PullRequestDeviceSmoke", baseline)
        self.assertIn("@PullRequestDeviceSmoke", original)
        self.assertIn("@MediaContainmentAcceptance", original)
        method = "characterizeDirectStillTransportWithFixedSyntheticCorpus"
        self.assertIn("fun " + method + "()", baseline)
        self.assertNotIn("fun " + method + "()", original)
        case = "dev.ipf.whitenoise.android.media.sandbox.MediaWorkerBaselineDeviceTest#" + method
        focused = self.run_dispatch("workflow_dispatch", "false", "false", "false", "true")
        self.assertIn(case, focused)
        required = (ROOT / "config/instrumented-required-cases.txt").read_text().splitlines()
        for line in required:
            if any("." + name + "#" in line for name in (
                "IsolatedMediaDecoderDeviceTest", "AnimationSourceAdmissionDeviceTest", "MediaCodecCorpusDeviceTest",
                "MediaWorkerDomainDeviceTest", "MediaWorkerUiDeviceTest",
            )):
                self.assertIn(line, focused)
        smoke = self.run_dispatch("pull_request")
        self.assertIn("RunnerArguments.annotation=dev.ipf.whitenoise.android.PullRequestDeviceSmoke", smoke)
        self.assertNotIn("MediaContainmentAcceptance", smoke)
        self.assertNotIn(case, smoke)

    def test_domain_canary_runs_on_pull_requests_and_in_containment(self):
        """The cross- versus same-domain canary is quick enough for every PR and stays in the focused lane."""
        directory = ROOT / "app/src/androidTest/java/dev/ipf/whitenoise/android/media/sandbox"
        source = (directory / "MediaWorkerDomainDeviceTest.kt").read_text()
        self.assertIn("@PullRequestDeviceSmoke", source)
        self.assertIn("@MediaContainmentAcceptance", source)
        case = ("dev.ipf.whitenoise.android.media.sandbox.MediaWorkerDomainDeviceTest#"
                "retainedStateReachesTheSameDomainOnlyNeverAnotherDomain")
        self.assertIn(case, (ROOT / "config/instrumented-required-cases.txt").read_text())

    def test_healthy_timing_fixture_is_excluded_from_all_existing_suites(self):
        directory=ROOT/'app/src/androidTest/java/dev/ipf/whitenoise/android/media/sandbox'
        source=(directory/'MediaWorkerHealthyBaselineDeviceTest.kt').read_text()
        self.assertIn('@ManualDeviceFixture',source)
        for annotation in ('@PullRequestDeviceSmoke','@MediaContainmentAcceptance','@ResponsivenessDeviceAcceptance','@MdkAdoptionDeviceAcceptance'):
            self.assertNotIn(annotation,source)
        healthy='MediaWorkerHealthyBaselineDeviceTest'
        routes = [
            ('pull_request',),
            ('push',),
            ('workflow_dispatch',),
            ('workflow_dispatch','false','false','false','true'),
            ('workflow_dispatch','false','false','true'),
            ('workflow_dispatch','false','false','false','false','false','true'),
        ]
        for args in routes:
            output=self.run_dispatch(*args)
            self.assertNotIn(healthy,output)
            if len(args) == 1:
                self.assertIn('notAnnotation=dev.ipf.whitenoise.android.ManualDeviceFixture',output)
        required=(ROOT/'config/instrumented-required-cases.txt').read_text()
        self.assertNotIn(healthy,required)
        runner=(directory/'MediaWorkerBaseline.kt').read_text()
        self.assertIn('run(it, includeNegativeProbes = true)',runner)
        self.assertIn('run(it, includeNegativeProbes = false)',runner)
        self.assertIn('if (includeNegativeProbes)',runner)
        self.assertIn('probe("watchdog_stimulus", transport, binding, MediaDecodePolicy.DEBUG_HANG)',runner)
        self.assertIn('"application_debuggable"',runner)

    def test_av_capability_capture_is_required_only_by_containment_selection(self):
        directory = ROOT / "app/src/androidTest/java/dev/ipf/whitenoise/android/media/sandbox"
        source = (directory / "MediaAvCapabilityDeviceTest.kt").read_text()
        self.assertIn("@MediaContainmentAcceptance", source)
        self.assertNotIn("@PullRequestDeviceSmoke", source)
        method = "characterizeSelectedDescriptorPlatformMediaFromAnIsolatedUid"
        self.assertIn("fun " + method + "()", source)
        case = "dev.ipf.whitenoise.android.media.sandbox.MediaAvCapabilityDeviceTest#" + method
        focused = self.run_dispatch("workflow_dispatch", "false", "false", "false", "true")
        self.assertIn(case, focused)
        required = (ROOT / "config/instrumented-required-cases.txt").read_text().splitlines()
        names = ("IsolatedMediaDecoderDeviceTest", "AnimationSourceAdmissionDeviceTest",
                 "MediaCodecCorpusDeviceTest", "MediaWorkerBaselineDeviceTest")
        for line in required:
            if any("." + name + "#" in line for name in names):
                self.assertIn(line, focused)
        smoke = self.run_dispatch("pull_request")
        self.assertNotIn(case, smoke)
        self.assertIn("RunnerArguments.annotation=dev.ipf.whitenoise.android.PullRequestDeviceSmoke", smoke)

    def test_outbound_share_dispatch_is_focused_and_rejects_overlapping_suites(self):
        """Real package visibility uses its own emulator users without also running the full suite."""
        self.assertEqual(
            self.run_dispatch("workflow_dispatch", "false", "false", "false", "false", "true"),
            "run-outbound-share-contract.sh",
        )
        for flags in (("true", "false", "false", "false"), ("false", "true", "false", "false"), ("false", "false", "true", "false"), ("false", "false", "false", "true")):
            with self.subTest(flags=flags), self.assertRaises(subprocess.CalledProcessError):
                self.run_dispatch("workflow_dispatch", *flags, "true")

    def test_review_demo_dispatch_remains_available(self):
        """An explicit review-demo dispatch hands off to its isolated runner."""
        self.assertEqual(self.run_dispatch("workflow_dispatch", "true", "false"), "run-review-demo-e2e.sh")

    def test_document_provider_dispatch_remains_available(self):
        """An explicit document-provider dispatch hands off to its matrix runner."""
        self.assertEqual(self.run_dispatch("workflow_dispatch", "false", "true"), "run-document-provider-matrix.sh")

    def test_master_push_checks_native_correctness_without_timing_benchmark(self):
        """Master pushes run the full app suite and native verifier, never the timing benchmark."""
        output = self.run_dispatch("push")
        self.assertIn(":app:connectedDevZapstoreDebugAndroidTest", output)
        self.assertIn(":cryptoBenchmark:connectedReleaseAndroidTest", output)
        self.assertIn("NostrEventVerifierInstrumentedTest", output)
        self.assertNotIn("Bip340PhysicalBenchmark", output)

    def test_pull_request_checks_native_correctness_without_timing_benchmark(self):
        """Pull requests run the smoke annotation and native verifier, never the timing benchmark."""
        output = self.run_dispatch("pull_request")
        self.assertIn("PullRequestDeviceSmoke", output)
        self.assertIn(":cryptoBenchmark:connectedReleaseAndroidTest", output)
        self.assertIn("NostrEventVerifierInstrumentedTest", output)
        self.assertNotIn("Bip340PhysicalBenchmark", output)

    def test_both_opt_in_suites_are_rejected(self):
        """Selecting both opt-in suites in one dispatch is refused."""
        with self.assertRaises(subprocess.CalledProcessError) as caught:
            self.run_dispatch("workflow_dispatch", "true", "true")
        self.assertIn("Select one", caught.exception.stderr)

    def test_app_failure_cannot_be_hidden_by_passing_native_suite(self):
        """A failing app suite stops the run before the native suite can report success."""
        for event in ("push", "pull_request"):
            with self.subTest(event=event):
                with self.assertRaises(subprocess.CalledProcessError) as caught:
                    self.run_dispatch(event, fail_app=True)
                self.assertEqual(caught.exception.returncode, 23)

    def test_full_suite_checks_required_cases_after_the_app_suite(self):
        """Post-merge and plain dispatch runs verify required cases between the app and native suites."""
        for event in ("push", "workflow_dispatch"):
            with self.subTest(event=event):
                lines = self.run_dispatch(event, "false", "false").splitlines()
                check = "required-cases app/build/outputs/androidTest-results/connected"
                self.assertIn(check, lines)
                app = next(i for i, line in enumerate(lines) if ":app:connectedDevZapstoreDebugAndroidTest" in line)
                native = next(i for i, line in enumerate(lines) if ":cryptoBenchmark:connectedReleaseAndroidTest" in line)
                self.assertLess(app, lines.index(check))
                self.assertLess(lines.index(check), native)
                self.assertNotIn("PullRequestDeviceSmoke", lines[app])

    def test_sharded_master_push_splits_suite_and_runs_native_once(self):
        """Each shard runs its slice; the merged-shard job owns the required-case check."""
        outputs = [self.run_dispatch("push", env={"INSTRUMENTED_SHARD_COUNT": "2", "INSTRUMENTED_SHARD_INDEX": str(index)})
                   for index in (0, 1)]
        for index, output in enumerate(outputs):
            self.assertIn("numShards=2", output)
            self.assertIn(f"shardIndex={index}", output)
            self.assertNotIn("required-cases", output)
        self.assertIn(":cryptoBenchmark:connectedReleaseAndroidTest", outputs[0])
        self.assertNotIn(":cryptoBenchmark:", outputs[1])

    def test_invalid_shard_is_rejected(self):
        """A shard index outside the declared count cannot silently run nothing."""
        for env in ({"INSTRUMENTED_SHARD_COUNT": "2", "INSTRUMENTED_SHARD_INDEX": "2"},
                    {"INSTRUMENTED_SHARD_COUNT": "x", "INSTRUMENTED_SHARD_INDEX": "0"}):
            with self.subTest(env=env), self.assertRaises(subprocess.CalledProcessError) as caught:
                self.run_dispatch("push", env=env)
            self.assertEqual(caught.exception.returncode, 2)

    def test_unsharded_full_suite_passes_no_shard_arguments(self):
        """Single-job full suites keep the exact unsharded Gradle invocation."""
        self.assertNotIn("numShards", self.run_dispatch("push"))

    def test_merged_shard_check_reads_both_artifact_layouts(self):
        """Shard 1 has no cryptoBenchmark results, so its artifact is rooted at app/build."""
        import yaml
        workflow = yaml.safe_load((ROOT / ".github/workflows/android-instrumented.yml").read_text())
        step = next(step["run"] for step in workflow["jobs"]["instrumented-required-cases"]["steps"]
                    if step.get("name") == "Check shards are disjoint and required cases ran")
        cases = [line.strip() for line in (ROOT / "config/instrumented-required-cases.txt").read_text().splitlines()
                 if line.strip() and not line.startswith("#")]

        def write_results(directory, shard_cases):
            directory.mkdir(parents=True)
            suite = ET.Element("testsuite")
            for case in shard_cases:
                classname, name = case.split("#")
                ET.SubElement(suite, "testcase", classname=classname, name=name)
            ET.ElementTree(suite).write(directory / "TEST-shard.xml")

        def run_step(shard_one_cases, *, with_shard_one=True):
            with tempfile.TemporaryDirectory() as temp:
                shards = pathlib.Path(temp) / "shards"
                full = shards / "android-instrumented-reports"
                write_results(full / "app/build/outputs/androidTest-results/connected/debug/flavors/devZapstore",
                              cases[::2])
                write_results(full / "cryptoBenchmark/build/outputs/androidTest-results/connected/release", [])
                if with_shard_one:
                    write_results(shards / "android-instrumented-reports-shard-1"
                                  / "outputs/androidTest-results/connected/debug/flavors/devZapstore", shard_one_cases)
                return subprocess.run(["bash", "-c", step], cwd=ROOT, env={**os.environ, "RUNNER_TEMP": temp},
                                      capture_output=True, text=True)

        self.assertEqual(run_step(cases[1::2]).returncode, 0)
        self.assertNotEqual(run_step(cases[1::2][1:]).returncode, 0)
        self.assertNotEqual(run_step(cases[1::2], with_shard_one=False).returncode, 0)
        duplicated = run_step(cases[1::2] + cases[:1])
        self.assertNotEqual(duplicated.returncode, 0)
        self.assertIn(f"{cases[0]} ran in shards [0, 1]", duplicated.stderr)

    def test_only_master_pushes_and_full_suite_dispatches_shard(self):
        """connected_shards splits a dispatched full suite and rejects focused suites."""
        import yaml
        workflow = yaml.safe_load((ROOT / ".github/workflows/android-instrumented.yml").read_text())
        step = next(step for step in workflow["jobs"]["changes"]["steps"] if step.get("id") == "shards")
        self.assertEqual(workflow["jobs"]["changes"]["outputs"]["connected_shards"], "${{ steps.shards.outputs.count }}")

        def count(event, requested="", focused=""):
            with tempfile.TemporaryDirectory() as temp:
                output = pathlib.Path(temp) / "output"
                result = subprocess.run(["bash", "-c", step["run"]], capture_output=True, text=True, env={
                    **os.environ, "GITHUB_OUTPUT": str(output), "CI_EVENT": event,
                    "SHARDS_REQUESTED": requested, "FOCUSED_SUITE": focused})
                return result.returncode, output.read_text() if output.exists() else ""

        self.assertEqual(count("push"), (0, "count=2\n"))
        self.assertEqual(count("pull_request"), (0, "count=1\n"))
        self.assertEqual(count("workflow_dispatch", "false", "false"), (0, "count=1\n"))
        self.assertEqual(count("workflow_dispatch", "true", "false"), (0, "count=2\n"))
        self.assertEqual(count("workflow_dispatch", "true", "true"), (1, ""))
        self.assertEqual(count("workflow_dispatch", "false", "true"), (0, "count=1\n"))

    def test_pull_request_smoke_does_not_require_full_suite_cases(self):
        """Bounded PR smoke runs stay annotation-selected and skip the full-suite case list."""
        output = self.run_dispatch("pull_request")
        self.assertIn("PullRequestDeviceSmoke", output)
        self.assertNotIn("required-cases", output)

    def test_missing_required_case_fails_the_full_suite(self):
        """A required case that skipped or disappeared fails the run before the native suite."""
        with self.assertRaises(subprocess.CalledProcessError) as caught:
            self.run_dispatch("push", fail_required=True)
        self.assertEqual(caught.exception.returncode, 29)
        self.assertNotIn(":cryptoBenchmark:connectedReleaseAndroidTest", caught.exception.stdout)

    def test_responsiveness_dispatch_is_scoped_and_checks_required_cases(self):
        """Focused device acceptance excludes native benchmarks but cannot omit required cases."""
        output = self.run_dispatch("workflow_dispatch", "false", "false", "true")
        self.assertIn("ResponsivenessDeviceAcceptance", output)
        self.assertIn("timeout_msec=120000", output)
        self.assertIn("timeout --signal=INT --kill-after=30s 25m", (ROOT / "scripts/run-android-instrumented-tests.sh").read_text())
        self.assertIn("required-cases", output)
        self.assertNotIn(":cryptoBenchmark:", output)
        required = (ROOT / "config/instrumented-required-cases.txt").read_text().splitlines()
        test_directory = ROOT / "app/src/androidTest/java"
        for source in test_directory.rglob("*.kt"):
            if "\n@ResponsivenessDeviceAcceptance\n" in source.read_text():
                cases = [line for line in required if f".{source.stem}#" in line]
                self.assertTrue(cases, f"{source.stem} has no required responsiveness case")
                for case in cases:
                    self.assertIn(case, output)
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_dispatch("workflow_dispatch", "false", "false", "true", fail_required=True)
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_dispatch("workflow_dispatch", "true", "false", "true")
