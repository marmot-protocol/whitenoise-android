"""Runner contracts: only an emulator with the isolated package reaches the instrumentation."""

import json
import re
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import background_receipt_runner as runner
from media_lifecycle_runner import STATUS_PREFIX


class BackgroundReceiptRunnerTest(unittest.TestCase):
    """Host-only guard rails; the Android behavior is qualified by the device run, not by these."""

    def setUp(self):
        self.wifi = mock.Mock()
        self.wifi.prepare.return_value = "546573744150"
        patcher = mock.patch.object(runner, "WifiAssociation", return_value=self.wifi)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_a_physical_serial_or_unknown_profile_is_refused_before_any_adb_call(self):
        """The fixture is for disposable emulators only; nothing reaches adb for a refused device or profile."""
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(runner, "adb_command") as adb:
            output = Path(directory) / "out.json"
            for serial, profile in (("PHYSICAL000TEST", "reference-api30-arm64"), ("emulator-5554", "pixel-api37-arm64"),
                                    ("emulator-5554", "no-such-profile")):
                with self.assertRaises(ValueError):
                    runner.run("adb", serial, Path(directory), output, profile)
            adb.assert_not_called()

    def test_the_instrumentation_command_targets_only_the_isolated_package_and_one_test(self):
        """Each stage names the isolated test package, the class, its stage and session, and never installs."""
        for stage in runner.STAGES:
            with mock.patch.object(runner.subprocess, "run") as run:
                run.return_value.stdout = "OK (1 test)"
                runner.instrument("adb", "emulator-5554", (4001, 4002), stage, "session", "546573744150")
            command = run.call_args.args[0]
            self.assertNotIn("fixturePauseFirstResume", command)
            self.assertEqual(["adb", "-s", "emulator-5554"], command[:3])
            self.assertEqual(runner.TEST, command[command.index("class") + 1])
            self.assertEqual(stage, command[command.index("fixtureBackgroundStage") + 1])
            self.assertEqual("session", command[command.index("fixtureRestartSession") + 1])
            self.assertEqual("546573744150", command[command.index("fixtureWifiSsidHex") + 1])
            self.assertTrue(command[-1].startswith("dev.ipf.whitenoise.android.medialatency.test/"))
            self.assertFalse({"uninstall", "install", "clear"} & set(command))

    def test_the_optional_pause_is_only_applied_to_the_resume_process(self):
        """The first process must download normally until the platform interrupts it."""
        for stage in runner.STAGES:
            with mock.patch.object(runner.subprocess, "run") as run:
                runner.instrument("adb", "emulator-5554", (4001, 4002), stage, "session", "546573744150", True)
            command = run.call_args.args[0]
            self.assertEqual(stage == "resume", "fixturePauseFirstResume" in command)

    def test_an_unknown_stage_is_refused_before_adb(self):
        """Only the two declared stages can be launched."""
        with mock.patch.object(runner.subprocess, "run") as run, self.assertRaises(ValueError):
            runner.instrument("adb", "emulator-5554", (4001, 4002), "prepare", "session", "546573744150")
        run.assert_not_called()

    def test_only_a_crash_after_the_held_row_counts_as_the_hand_off(self):
        """The main stage must crash after reporting the held row; a pass, or a crash without it, is a failure."""
        crash = "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n"
        held = [{"phase": "background-receipt-held"}]
        with mock.patch.object(runner, "metrics_of", return_value=held), \
                mock.patch.object(runner, "passed", return_value=False):
            self.assertTrue(runner.ended_abruptly(crash))
            self.assertFalse(runner.ended_abruptly("no crash marker"))
        with mock.patch.object(runner, "metrics_of", return_value=[]), \
                mock.patch.object(runner, "passed", return_value=False):
            self.assertFalse(runner.ended_abruptly(crash))
        with mock.patch.object(runner, "metrics_of", return_value=held), \
                mock.patch.object(runner, "passed", return_value=True):
            self.assertFalse(runner.ended_abruptly(crash))


    def test_failure_diagnostics_retains_only_a_category_and_fixture_line_numbers(self):
        """A failed resume names its source assertion without retaining exception text, accounts or foreign frames."""
        output = (
            "INSTRUMENTATION_STATUS: stack=kotlinx.coroutines.TimeoutCancellationException: private-account\n"
            "    at dev.ipf.whitenoise.android.media.IncomingAttachmentBackgroundDownloadAndroidTest"
            "$runResume$2.invokeSuspend(IncomingAttachmentBackgroundDownloadAndroidTest.kt:445)\n"
            "    at dev.ipf.whitenoise.android.media.IncomingAttachmentBackgroundDownloadAndroidTest"
            ".runResume(IncomingAttachmentBackgroundDownloadAndroidTest.kt:447)\n"
            "    at private.Account.read(Private.kt:123)\n"
            "INSTRUMENTATION_RESULT: stream=private-account\nINSTRUMENTATION_CODE: -1\n"
        )
        diagnostic = runner.failure_diagnostics(output)
        self.assertEqual({"kind": "timeout", "fixture_lines": [445, 447]}, diagnostic)
        self.assertNotIn("private", json.dumps(diagnostic))

    def test_failure_diagnostics_does_not_infer_a_reason_without_a_stack_header(self):
        """A timeout mentioned in arbitrary output cannot stand in for the instrumentation's real exception."""
        diagnostic = runner.failure_diagnostics("private text says TimeoutException\nINSTRUMENTATION_CODE: -1\n")
        self.assertEqual({"kind": "instrumentation-failure", "fixture_lines": []}, diagnostic)

    def test_suspend_boundaries_are_closed_and_never_export_stack_messages(self):
        """Known suspend helpers retain bounded source positions; arbitrary frames and identities stay private."""
        output = (
            "INSTRUMENTATION_STATUS: stack=kotlinx.coroutines.TimeoutCancellationException: private-account\n"
            "    at dev.ipf.whitenoise.android.media.AndroidAttachmentFixtureSenderKt$awaitAndroidFixtureReferences$2"
            ".invokeSuspend(AndroidAttachmentFixtureSender.kt:232)\n"
            "    at dev.ipf.whitenoise.android.media.MediaLifecycleAttachmentProbe$projectRequests$2"
            ".invokeSuspend(MediaLifecycleAttachmentProbe.kt:422)\n"
            "    at private.Account.read(Private.kt:123)\n"
        )
        diagnostic = runner.failure_diagnostics(output)
        self.assertEqual(diagnostic, {"kind": "timeout", "fixture_lines": [], "boundary_lines": [
            {"boundary": "receiver-projection", "line": 422}, {"boundary": "sender-publication", "line": 232},
        ]})
        self.assertNotIn("private", json.dumps(diagnostic))

    def test_a_timeout_without_fixture_frames_still_names_the_wait_that_failed(self):
        """The resume wait's coroutine stack holds no fixture frame, so the fixture's own closed row names it."""
        row = {"phase": "background-receipt-wait-failed", "wait": "resumed-work", "reason": "expired",
               "bound_ms": 430000}
        output = (
            f"{STATUS_PREFIX}{json.dumps(row)}\n"
            "INSTRUMENTATION_STATUS: stack=kotlinx.coroutines.TimeoutCancellationException: private-account\n"
            "    at kotlinx.coroutines.TimeoutKt.TimeoutCancellationException(Timeout.kt:189)\n"
            "INSTRUMENTATION_CODE: -1\n"
        )
        self.assertEqual(runner.failure_diagnostics(output), {"kind": "timeout", "fixture_lines": [], "wait_failure": {
            "wait": "resumed-work", "reason": "expired", "bound_ms": 430000,
        }})

    def test_resume_pause_failures_retain_the_specific_reason_without_the_stack_message(self):
        """Each missed pause condition must survive redaction in the resume stage report."""
        for reason in ("pause-demand-count", "pause-too-short", "pause-retry-missing", "pause-recovery-attempt"):
            with self.subTest(reason=reason):
                failure = {"wait": "resumed-work", "reason": reason, "bound_ms": 430000}
                row = {"phase": "background-receipt-wait-failed", **failure}
                output = (f"{STATUS_PREFIX}{json.dumps(row)}\n"
                          "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: private-account\n"
                          "INSTRUMENTATION_CODE: -1\n")
                diagnostic = runner.failure_diagnostics(output)
                self.assertEqual(diagnostic["wait_failure"], failure)
                self.assertNotIn("private-account", json.dumps(diagnostic))

    def test_a_failed_wait_exports_only_closed_names_and_a_bounded_duration(self):
        """Unknown labels and out-of-range bounds from a changed fixture stay unnamed instead of leaking text."""
        rows = [{"phase": "background-receipt-wait-failed", "wait": "resumed-work", "reason": "resumed-runs-exhausted",
                 "bound_ms": 430000},
                {"phase": "background-receipt-wait-failed", "wait": "private-account", "reason": "private",
                 "bound_ms": 10 ** 12}]
        output = "".join(f"{STATUS_PREFIX}{json.dumps(row)}\n" for row in rows) + "INSTRUMENTATION_CODE: -1\n"
        self.assertEqual(runner.wait_failure(output), {"wait": "unlisted", "reason": "unlisted", "bound_ms": None})
        self.assertEqual(runner.wait_failure(output.split("\n", 1)[0] + "\n")["reason"], "resumed-runs-exhausted")
        self.assertIsNone(runner.wait_failure("INSTRUMENTATION_CODE: -1\n"))
        unhashable = {"phase": "background-receipt-wait-failed", "wait": ["resumed-work"], "reason": {"x": 1},
                      "bound_ms": 1}
        self.assertEqual(runner.wait_failure(f"{STATUS_PREFIX}{json.dumps(unhashable)}\n"),
                         {"wait": "unlisted", "reason": "unlisted", "bound_ms": 1})

    def test_the_closed_wait_names_match_the_fixture_that_reports_them(self):
        """A wait renamed or added on the device side must be added here too, or the runner would hide it."""
        source = (Path(__file__).resolve().parents[2] / "app/src/androidTest/java/dev/ipf/whitenoise/android/media"
                  / "BackgroundReceiptFixtureWaits.kt").read_text()
        waits = source.split("enum class BackgroundReceiptWait(", 1)[1].split("\n}\n", 1)[0]
        failures = source.split("enum class WaitFailure(", 1)[1].split("\n}\n", 1)[0]
        self.assertEqual(set(re.findall(r'^    \w+\("([a-z-]+)"\),?$', waits, re.MULTILINE)), runner.WAIT_LABELS)
        self.assertEqual(set(re.findall(r'^    \w+\("([a-z-]+)"\),?$', failures, re.MULTILINE)), runner.WAIT_FAILURES)

    def test_progress_boundaries_alone_never_qualify_the_fixture(self):
        """A closed progress stage is useful on failure but supplies none of the required device/checker facts."""
        from background_receipt_checker import check_background_receipt
        self.assertFalse(check_background_receipt(
            [{"phase": "background-receipt-stage", "stage": "network_policy_start"}], [],
        )["passed"])

    def test_timeouts_retain_closed_metrics_without_qualifying_the_attempt(self):
        """Policy and scheduler facts survive report writing while the original timeout still fails."""
        diagnostics = [
            {
                "phase": "background-receipt-policy-timeout", "case": "NetworkHeld", "stage": stage,
                "allowed_types": [], "expected_types": ["Video"], "wifi_only_types": ["Video"],
                "networks": ["WiFi", "Metered"], "account_state": "SignedIn", "paused": False,
                "validated_internet": True, "approval_applied": False,
            }
            for stage in ("HostPolicy", "NativeApproval")
        ] + [
            {"phase": "background-receipt-stage", "stage": stage}
            for stage in (
                "wifi_command_start", "wifi_command_complete", "wifi_snapshot_wait_start",
                "wifi_snapshot_confirmed", "wifi_validation_start", "wifi_validation_complete",
                "policy_update_start", "policy_update_complete",
            )
        ] + [{
            "phase": "background-receipt-stall", "native_states": "[PAUSED]", "work_states": "[[ENQUEUED]]",
            "native_transfers": [{"read": True, "block_reason": "none", "attempt": 1, "retry_in_s": None}],
            "scheduling": {
                "snapshot_available": True, "platform_snapshot_available": True,
                "device_idle": False, "power_save": False,
                "background_restricted": False,
                "work": [{"state": "ENQUEUED", "run_attempt_count": 3, "stop_reason": 3,
                          "eligible_in_ms": 90000, "network_requirement": "CONNECTED",
                          "storage_not_low_required": True, "system_job_count": 1, "pending_reasons": [10]}],
            },
            "native_worker": {
                "snapshot_available": True,
                "operations": {"worker_attachment_pass": {"started": 22, "successes": 0, "failures": 22,
                                                          "in_flight": 0, "oldest_in_flight_ms": 0}},
            },
        }, {"phase": "background-receipt-stall-fresh-approval", "moved": True,
            "read_failed": False, "waited_ms": 250}]
        for diagnostic in diagnostics:
            instrument_output = (
                "INSTRUMENTATION_STATUS: controlled_attachment_json=" + json.dumps(diagnostic) + "\n"
                "INSTRUMENTATION_STATUS: stack=kotlinx.coroutines.TimeoutCancellationException: private-account\n"
                "FAILURES!!!\nINSTRUMENTATION_CODE: -1\n"
            )
            server = mock.Mock(server_port=4001, ledger=mock.Mock(snapshot=mock.Mock(return_value=[])))
            server.network_validation_seen.is_set.return_value = True
            relay = mock.Mock(port=4002)

            def adb(_adb, _serial, *args):
                """Only the runner's fixed emulator and package probes receive synthetic replies."""
                if "ro.kernel.qemu" in args:
                    return "1\n"
                if "list" in args:
                    return f"package:{runner.APP}\n"
                if "ro.build.version.sdk" in args:
                    return "30\n"
                return "arm64-v8a\n"

            with self.subTest(stage=diagnostic.get("stage", diagnostic["phase"])), \
                    tempfile.TemporaryDirectory() as directory, \
                    mock.patch.object(runner, "adb_command", side_effect=adb), \
                    mock.patch.object(runner, "FixtureServer", return_value=server), \
                    mock.patch.object(runner, "FixtureRelay", return_value=relay), \
                    mock.patch.object(runner, "instrument", return_value=instrument_output) as instrument, \
                    mock.patch.object(runner.time, "sleep"):
                output = Path(directory) / "out.json"
                with self.assertRaises(RuntimeError):
                    runner.run("adb", "emulator-5554", Path(directory), output)
                report = json.loads(output.read_text())
            self.assertEqual([diagnostic], report["metrics"])
            self.assertEqual({"kind": "timeout", "fixture_lines": []}, report["stages"][0]["failure"])
            self.assertFalse(report["qualified"])
            self.assertFalse(report["instrumentation_passed"])
            self.assertFalse(report["process_ended_abruptly"])
            self.assertEqual(1, instrument.call_count, "a timeout never launches resume")
            self.assertNotIn("private-account", json.dumps(report))
            self.wifi.prepare.assert_called_once()
            self.wifi.cleanup.assert_called_once()
            self.wifi.reset_mock()

    def test_two_stage_oracle_requires_requested_pause_and_wifi_cleanup(self):
        """A routine success fails if a pause was requested or Wi-Fi cleanup failed."""
        from test_background_receipt_checker import MAIN, HELD, RESUMED, ledger
        prefix = "INSTRUMENTATION_STATUS: controlled_attachment_json="
        main = "\n".join(prefix + json.dumps(row) for row in (MAIN, HELD)) + "\nProcess crashed.\n"
        resume = prefix + json.dumps(RESUMED) + "\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n"
        for cleanup_fails, pause in ((False, False), (True, False), (False, True)):
            self.wifi.reset_mock()
            self.wifi.cleanup.side_effect = ValueError("controlled cleanup failure") if cleanup_fails else None
            events = ledger()
            snapshots = iter([[], events])
            server = mock.Mock(server_port=4001, ledger=mock.Mock(snapshot=mock.Mock(
                side_effect=lambda: next(snapshots, events))))
            server.network_validation_seen.is_set.return_value = True
            relay = mock.Mock(port=4002)

            def adb(_adb, _serial, *args):
                if "ro.kernel.qemu" in args:
                    return "1\n"
                if "list" in args:
                    return f"package:{runner.APP}\n"
                if "ro.build.version.sdk" in args:
                    return "30\n"
                return "arm64-v8a\n"

            scope = "full-with-receipt-pause" if pause else "full"
            with self.subTest(cleanup_fails=cleanup_fails, pause=pause), tempfile.TemporaryDirectory() as directory, \
                    mock.patch.dict(runner.os.environ, FIXTURE_SCOPE=scope), \
                    mock.patch.object(runner, "adb_command", side_effect=adb), \
                    mock.patch.object(runner, "FixtureServer", return_value=server), \
                    mock.patch.object(runner, "FixtureRelay", return_value=relay), \
                    mock.patch.object(runner, "instrument", side_effect=[main, resume]) as instrument, \
                    mock.patch.object(runner, "release_held_body"), \
                    mock.patch.object(runner.time, "sleep"):
                output = Path(directory) / "out.json"
                if cleanup_fails or pause:
                    with self.assertRaises(RuntimeError):
                        runner.run("adb", "emulator-5554", Path(directory), output)
                else:
                    runner.run("adb", "emulator-5554", Path(directory), output)
                report = json.loads(output.read_text())
            self.assertEqual(instrument.call_args.args[-1], pause)
            self.assertEqual(report["receipt_check"]["passed"], not pause)
            self.assertTrue(report["instrumentation_passed"])
            self.assertEqual(report["qualified"], not (cleanup_fails or pause))
            self.assertEqual(report["wifi_cleanup_failed"], cleanup_fails)
            self.assertEqual(instrument.call_count, 2)
            self.wifi.prepare.assert_called_once()
            self.wifi.cleanup.assert_called_once()

    def test_only_the_held_request_ending_releases_the_hand_off(self):
        """An unrelated disconnect after the stop does not end the wait; the held request's own disconnect does."""
        events = [
            {"seq": 1, "request": 7, "kind": "held"},
            {"seq": 2, "request": None, "kind": "platform_stop_marker"},
            {"seq": 3, "request": 9, "kind": "disconnect"},
        ]
        self.assertFalse(runner.held_request_ended(events))
        self.assertTrue(runner.held_request_ended(events + [{"seq": 4, "request": 7, "kind": "hold_timeout"}]))
        self.assertFalse(runner.held_request_ended([{"seq": 1, "request": 7, "kind": "disconnect"}]))


    def test_an_interrupted_request_still_open_stops_the_attempt_before_resume(self):
        """A resume must not overlap the interrupted request, so an unseen disconnect ends the attempt as failed."""

        class Service:
            """A stand-in for the fixture server and relay: no sockets, an empty ledger."""

            server_port = 4001
            port = 4002

            def __init__(self, *_):
                self.ledger = mock.Mock(snapshot=mock.Mock(return_value=[]))
                self.network_validation_seen = mock.Mock(is_set=mock.Mock(return_value=False))

            def serve_forever(self):
                """Returns at once, as a stopped server would."""

            def shutdown(self):
                """Nothing to stop."""

            def server_close(self):
                """Nothing to close."""

        def adb(_adb, _serial, *args):
            """Answers the emulator, package and property probes the runner makes."""
            if "ro.kernel.qemu" in args:
                return "1\n"
            if "list" in args:
                return f"package:{runner.APP}\n"
            return ""

        stages = []
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(runner, "adb_command", side_effect=adb), \
                mock.patch.object(runner, "FixtureServer", Service), \
                mock.patch.object(runner, "FixtureRelay", Service), \
                mock.patch.object(runner, "instrument", side_effect=lambda *a: stages.append(a[3]) or "out"), \
                mock.patch.object(runner, "ended_abruptly", return_value=True), \
                mock.patch.object(runner, "release_held_body"), \
                mock.patch.object(runner, "await_held_disconnect", return_value=False), \
                mock.patch.object(runner, "metrics_of", return_value=[]), \
                mock.patch.object(runner, "result_lines", return_value=[]), \
                mock.patch.object(runner.time, "sleep"):
            output = Path(directory) / "out.json"
            with self.assertRaises(RuntimeError):
                runner.run("adb", "emulator-5554", Path(directory), output)
            report = json.loads(output.read_text())
        self.assertEqual(["main"], stages, "resume was never launched")
        self.assertFalse(report["instrumentation_passed"])
        self.assertEqual("held_request_still_open", report["stages"][-1]["skipped"])



class WifiStructuralFailureReportTest(unittest.TestCase):
    def test_actual_saved_parser_failure_is_redacted_before_any_stage(self):
        class Service:
            def __init__(self, *_):
                self.ledger = mock.Mock(snapshot=mock.Mock(return_value=[]))
                self.network_validation_seen = mock.Mock(is_set=mock.Mock(return_value=False))
            def server_close(self):
                pass
        calls = []
        def adb(_adb, _serial, *args, **kwargs):
            calls.append(args)
            if "ro.kernel.qemu" in args:
                return "1\n"
            if "packages" in args:
                return f"package:{runner.APP}\n"
            if args[-1] == "status":
                return "Wifi is enabled\nWifi is not connected\n"
            if args[-1] == "list-networks":
                return "Network Id SSID Security type\nprivate-network malformed\n"
            raise AssertionError("No association, mutation or instrumentation after malformed initial state")
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(runner, "adb_command", side_effect=adb), \
                mock.patch.object(runner, "FixtureServer", Service), \
                mock.patch.object(runner, "FixtureRelay", Service), \
                mock.patch.object(runner.time, "sleep"):
            output = Path(directory) / "out.json"
            with self.assertRaises(RuntimeError):
                runner.run("adb", "emulator-5554", Path(directory), output)
            report = json.loads(output.read_text())
        self.assertEqual(report["wifi_setup_failure"], "saved_network_row_unreadable")
        self.assertEqual(report["wifi_setup_structure"]["row_index"], 1)
        self.assertFalse(report["wifi_setup_structure"]["row_frame_valid"])
        self.assertFalse(report["wifi_setup_structure"]["id_checked"])
        self.assertTrue(all(type(value) in (int, bool) for value in report["wifi_setup_structure"].values()))
        self.assertEqual(report["stages"], [])
        self.assertEqual(report["http_get_requests"], 0)
        self.assertEqual(report["http_upload_requests"], 0)
        self.assertFalse(report["qualified"])
        self.assertNotIn("private-network", json.dumps(report))

if __name__ == "__main__":
    unittest.main()
