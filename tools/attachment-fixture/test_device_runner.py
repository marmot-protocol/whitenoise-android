"""Failure reports must survive instrumentation timeout and reverse-cleanup errors."""

from contextlib import closing
import json
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import device_runner
from fixture_server import Ledger


class RunnerContractTest(unittest.TestCase):
    """Mock only adb failures; servers and their durable ledger remain real."""

    def test_physical_run_refuses_owner_and_incomplete_fixture_before_binding(self):
        """Reject an explicit Owner target, a background user, and an incomplete APK pair."""
        serial = "physical"
        fixture_args = {"budget_profile": "pixel-api37-arm64", "physical_fixture_serial": serial}
        with patch.object(device_runner, "adb_command") as adb:
            with self.assertRaisesRegex(ValueError, "non-Owner Android user"):
                device_runner.run("adb", serial, Path("unused"), Path("unused"), android_user=0, **fixture_args)
            adb.assert_not_called()
            adb.side_effect = ["0", "10"]
            with self.assertRaisesRegex(ValueError, "must be foreground"):
                device_runner.run("adb", serial, Path("unused"), Path("unused"), **fixture_args)
            self.assertEqual(2, adb.call_count)
            adb.reset_mock(side_effect=True)
            adb.side_effect = ["0", "0"]
            with self.assertRaisesRegex(ValueError, "must be foreground"):
                device_runner.run("adb", serial, Path("unused"), Path("unused"), android_user=10, **fixture_args)
            self.assertEqual(2, adb.call_count)
            adb.reset_mock(side_effect=True)
            adb.side_effect = ["0", "10", "36", "arm64-v8a"]
            with self.assertRaisesRegex(ValueError, "API/ABI"):
                device_runner.run("adb", serial, Path("unused"), Path("unused"), android_user=10, **fixture_args)
            self.assertEqual(4, adb.call_count)
            adb.reset_mock(side_effect=True)
            adb.side_effect = ["0", "10", "37", "arm64-v8a", f"package:{device_runner.APP}"]
            with self.assertRaisesRegex(ValueError, "measurement APKs"):
                device_runner.run("adb", serial, Path("unused"), Path("unused"), android_user=10, **fixture_args)
            self.assertEqual(5, adb.call_count)
            adb.assert_called_with("adb", serial, "shell", "pm", "list", "packages", "--user", "10", device_runner.APP)

    def test_dedicated_single_user_fixture_retains_owner_default(self):
        """Keep the original dedicated-device entry point with an explicit user selector."""
        serial = "physical"
        with patch.object(device_runner, "adb_command") as adb:
            adb.side_effect = ["0", "0", "37", "arm64-v8a", ""]
            with self.assertRaisesRegex(ValueError, "measurement APKs"):
                device_runner.run(
                    "adb", serial, Path("unused"), Path("unused"),
                    physical_fixture_serial=serial, budget_profile="pixel-api37-arm64",
                )
            adb.assert_called_with("adb", serial, "shell", "pm", "list", "packages", "--user", "0", device_runner.APP)

    def test_physical_restart_scopes_both_instrumentation_runs_and_stop_to_fixture_user(self):
        """Use the same profile to capture, restart, and read the generated fixture."""
        serial = "physical"
        with tempfile.TemporaryDirectory() as root, patch.object(device_runner, "adb_command") as adb:
            adb.side_effect = [
                "0", "10", "37", "arm64-v8a", f"package:{device_runner.APP}\npackage:{device_runner.APP}.test",
                "", "", "", "OK (1 test)", "", "OK (1 test)", "37", "arm64-v8a", "", "", "",
            ]
            with patch.object(device_runner, "wait_for_ledger_completion", return_value=([], False)):
                with self.assertRaisesRegex(RuntimeError, "controlled received probe failed"):
                    device_runner.run(
                        "adb", serial, Path(root) / "server", Path(root) / "report.json",
                        budget_profile="pixel-api37-arm64", physical_fixture_serial=serial,
                        process_restart=True, android_user=10,
                    )

        calls = [call.args[2:] for call in adb.call_args_list]
        instrumentation = [call for call in calls if call[:3] == ("shell", "am", "instrument")]
        self.assertEqual(2, len(instrumentation))
        for call in instrumentation:
            self.assertEqual(("--user", "10"), call[5:7])
        self.assertIn(("shell", "am", "force-stop", "--user", "10", device_runner.APP), calls)

    def test_waits_for_delayed_upload_and_acquisition_completion(self):
        """A successful body can precede both durable terminal events by more than 100 ms."""
        with tempfile.TemporaryDirectory() as root, closing(Ledger(root)) as ledger:
            upload = ledger.event(None, "generated", "upload")
            ledger.event(upload, "generated", "upload_bytes", 1040)
            request = ledger.event(None, "generated", "get")
            ledger.event(request, "generated", "body_bytes", 1040)
            first_snapshot = threading.Event()
            snapshot = ledger.snapshot

            def observe():
                """Release finalization only after the waiter has observed incomplete evidence."""
                events = snapshot()
                first_snapshot.set()
                return events

            def finalize():
                """Persist each terminal event independently after the old fixed-delay window."""
                if first_snapshot.wait(2):
                    time.sleep(0.15)
                    ledger.event(request, "generated", "complete")
                    time.sleep(0.05)
                    ledger.event(upload, "generated", "upload_complete")

            thread = threading.Thread(target=finalize)
            thread.start()
            try:
                with patch.object(ledger, "snapshot", side_effect=observe):
                    events, finalized = device_runner.wait_for_ledger_completion(ledger, 0, timeout=2)
            finally:
                thread.join(3)
            self.assertFalse(thread.is_alive())
            self.assertTrue(finalized)
            self.assertEqual(snapshot(), events)
            self.assertEqual({"complete", "upload_complete"}, {e["kind"] for e in events[-2:]})

    def test_missing_terminal_events_time_out_without_discarding_evidence(self):
        """Neither complete body bytes nor one terminal event can qualify unfinished work."""
        for missing in ("complete", "upload_complete", "both"):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as root, closing(Ledger(root)) as ledger:
                ledger.event(None, "prior", "get")
                start = len(ledger.snapshot())
                upload = ledger.event(None, "generated", "upload")
                ledger.event(upload, "generated", "upload_bytes", 1040)
                request = ledger.event(None, "generated", "get")
                ledger.event(request, "generated", "body_bytes", 1040)
                if missing == "complete":
                    ledger.event(upload, "generated", "upload_complete")
                if missing == "upload_complete":
                    ledger.event(request, "generated", "complete")
                clock = iter((0, 0, 5))
                with patch.object(device_runner.time, "monotonic", side_effect=lambda: next(clock)), \
                        patch.object(device_runner.time, "sleep") as sleep:
                    events, finalized = device_runner.wait_for_ledger_completion(ledger, start, timeout=5)
                self.assertFalse(finalized)
                sleep.assert_called_once_with(0.01)
                self.assertEqual(ledger.snapshot()[start:], events)

    def test_unknown_length_wait_requires_both_correlated_terminals(self):
        """A probe disconnect and file completion are both required, while other modes still reject two GETs."""
        for missing in (None, "disconnect", "complete", "upload_complete", "acquisition_unavailable"):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as root, closing(Ledger(root)) as ledger:
                upload = ledger.event(None, "generated", "upload")
                ledger.event(upload, "generated", "upload_bytes", 4 * 1024 * 1024 + 16)
                if missing != "upload_complete":
                    ledger.event(upload, "generated", "upload_complete")
                ledger.event(None, "control", "hold_unknown_acquisition")
                probe = ledger.event(None, "generated", "get")
                for kind, value in (("range_offset", 0), ("unknown_content_length", 0), ("status", 200)):
                    ledger.event(probe, "generated", kind, value)
                ledger.event(probe, "generated", "body_bytes", 16384)
                if missing != "disconnect":
                    ledger.event(probe, "generated", "disconnect")
                transfer = ledger.event(None, "generated", "get")
                for kind, value in (("range_offset", 0), ("unknown_content_length", 0), ("status", 200),
                                    ("body_bytes", 2 * 1024 * 1024), ("held", 2 * 1024 * 1024)):
                    ledger.event(transfer, "generated", kind, value)
                ledger.event(None, "control", "release_acquisition")
                ledger.event(transfer, "generated", "body_bytes", 2 * 1024 * 1024 + 16)
                if missing != "complete":
                    ledger.event(transfer, "generated", "complete")
                if missing != "acquisition_unavailable":
                    ledger.event(None, "control", "acquisition_unavailable")
                events, finalized = device_runner.wait_for_unknown_length_completion(ledger, 0, timeout=0)
                self.assertEqual(missing is None, finalized)
                self.assertEqual(ledger.snapshot(), events)
                self.assertFalse(device_runner.wait_for_ledger_completion(ledger, 0, timeout=0)[1])

    def test_timeout_and_cleanup_failure_preserve_failed_report(self):
        """A bytes-valued timeout retains closed checkpoints and host evidence without qualifying unfinished work."""
        prefix = "INSTRUMENTATION_STATUS: controlled_attachment_json="
        checkpoint = {"phase": "fixture-stage", "stage": "resume-work-succeeded"}
        transcript = (prefix + json.dumps(checkpoint) + "\nPRIVATE-FIXTURE-CONTENT\n" +
                      prefix + '{"phase":"fixture-stage","stage":"PRIVATE"}\n' +
                      prefix + '{"phase":"fixture-stage","stage":"resume-work-succeeded","secret":"PRIVATE"}\n' +
                      prefix + '{"phase":"automatic-platform-resume","success":true}\n' +
                      prefix + '{"phase":"fixture-stage","stage":')

        def adb(_, serial, *args, **options):
            """Fail instrumentation and cleanup independently, after verified emulator setup."""
            self.assertEqual("emulator-5554", serial)
            if args[:3] == ("shell", "getprop", "ro.kernel.qemu"):
                return "1\n"
            if args[:4] == ("shell", "pm", "list", "packages"):
                return "package:" + device_runner.APP + "\n"
            if args[:2] == ("reverse", "--no-rebind"):
                return args[3].removeprefix("tcp:") + "\n"
            if args[:2] == ("reverse", "--remove"):
                raise subprocess.CalledProcessError(1, "adb")
            if args[:3] == ("shell", "am", "instrument"):
                raise subprocess.TimeoutExpired("adb", 180, output=transcript.encode(), stderr=b"PRIVATE device offline")
            return ""

        with tempfile.TemporaryDirectory() as root, patch.object(device_runner, "adb_command", side_effect=adb), \
                patch.object(device_runner.subprocess, "run", side_effect=subprocess.TimeoutExpired("logcat", 10)):
            output = Path(root) / "report.json"
            with self.assertRaises(RuntimeError):
                device_runner.run("adb", "emulator-5554", Path(root) / "server", output)
            report = json.loads(output.read_text())
            self.assertEqual("TimeoutExpired", report["failure_class"])
            self.assertTrue(report["failure_diagnostics"]["timed_out"])
            self.assertEqual("instrumentation", report["failure_diagnostics"]["stage"])
            self.assertEqual("unavailable", report["failure_diagnostics"]["crash_capture"])
            self.assertEqual("device-offline", report["failure_diagnostics"]["subprocess_status"])
            self.assertEqual([checkpoint], report["metrics"])
            self.assertNotIn("PRIVATE", output.read_text())
            self.assertFalse(report.get("instrumentation_passed", False))
            self.assertIn("ledger", report)
            self.assertTrue(report["reverse_cleanup_failed"])
            self.assertFalse(report["qualified"])

    def test_failed_instrumentation_keeps_redacted_diagnostics_and_never_qualifies(self):
        """Distinguish a crash from missing measurements without leaking captured messages or another process."""
        secret = "PRIVATE-FIXTURE-CONTENT"
        def adb(binary, serial, *args, **options):
            """Model an emulator whose instrumentation crashes after both reverse mappings are admitted."""
            if args[:3] == ("shell", "getprop", "ro.kernel.qemu"):
                return "1"
            if args[:4] == ("shell", "pm", "list", "packages"):
                return "package:" + device_runner.APP
            if args[:2] == ("reverse", "--no-rebind"):
                return args[3].removeprefix("tcp:") + "\n"
            if args[:3] == ("shell", "am", "instrument"):
                raise subprocess.CalledProcessError(1, [binary, "-s", serial, *args],
                    output="INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n" + secret, stderr=secret)
            return ""
        raw = ("FATAL EXCEPTION: main\nProcess: unrelated.app, PID: 10\njava.lang.OutOfMemoryError: " + secret +
               "\nFATAL EXCEPTION: main\nProcess: " + device_runner.APP +
               ", PID: 20\njava.lang.IllegalStateException: " + secret)
        with tempfile.TemporaryDirectory() as root, patch.object(device_runner, "adb_command", side_effect=adb), \
                patch.object(device_runner.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, raw)) as capture, \
                patch.object(device_runner, "wait_for_ledger_completion", return_value=([], False)):
            output = Path(root) / "report.json"
            with self.assertRaises(RuntimeError):
                device_runner.run("chosen-adb", "emulator-5554", Path(root) / "server", output)
            report = json.loads(output.read_text())
            self.assertEqual("CalledProcessError", report["failure_class"])
            self.assertEqual("process-crashed", report["failure_diagnostics"]["subprocess_status"])
            self.assertEqual(1, report["failure_diagnostics"]["adb_returncode"])
            self.assertTrue(report["failure_diagnostics"]["recent_app_crash"])
            self.assertEqual("java.lang.IllegalStateException", report["failure_diagnostics"]["recent_app_crash_class"])
            self.assertEqual([], report["metrics"])
            self.assertFalse(report["qualified"])
            self.assertFalse(report["reverse_cleanup_failed"])
            self.assertNotIn(secret, output.read_text())
            self.assertNotIn("unrelated.app", output.read_text())
            self.assertEqual(["chosen-adb", "-s", "emulator-5554", "logcat", "-b", "crash", "-d", "-t", "100", "-v", "brief"],
                             capture.call_args.args[0])
            self.assertEqual(10, capture.call_args.kwargs["timeout"])

    def test_failure_diagnostics_do_not_capture_physical_or_noninstrumentation_logs(self):
        """The diagnostic opt-in stays narrower than the runner's physical-fixture contract."""
        for physical, stage in ((True, "instrumentation"), (False, "reverse-binding")):
            with self.subTest(physical=physical, stage=stage), patch.object(device_runner.subprocess, "run") as capture:
                error = subprocess.CalledProcessError(1, ["PRIVATE-COMMAND"], stderr="PRIVATE-STDERR")
                details = device_runner.failure_diagnostics(error, stage, "adb", "emulator-5554", physical)
                capture.assert_not_called()
                self.assertEqual("unknown", details["subprocess_status"])
                self.assertNotIn("PRIVATE", json.dumps(details))
                self.assertNotIn("recent_app_crash", details)

    def test_rejects_physical_devices_before_any_adb_call(self):
        """Physical-device rejection precedes even read-only adb interaction."""
        with patch.object(device_runner, "adb_command", side_effect=AssertionError("must not contact device")):
            with self.assertRaises(ValueError):
                device_runner.run("adb", "PHYSICAL000TEST", Path("unused"), Path("unused"))

    def test_reverse_failures_keep_only_fixed_categories(self):
        """Classify binding and transport failures without exporting port numbers or raw error text."""
        cases = (("cannot rebind existing socket", "reverse-already-bound"),
                 ("cannot bind listener: Address already in use", "reverse-address-in-use"),
                 ("cannot bind listener: Permission denied", "reverse-permission-denied"),
                 ("cannot bind listener: unknown", "reverse-bind-failed"),
                 ("adb: device offline", "device-offline"))
        for message, expected in cases:
            with self.subTest(message=message), patch.object(device_runner.subprocess, "run") as capture:
                error = subprocess.CalledProcessError(1, ["PRIVATE-COMMAND"], stderr=message + " PRIVATE-DATA")
                details = device_runner.failure_diagnostics(error, "reverse-binding", "adb", "emulator-5554", False)
                self.assertEqual(expected, details["subprocess_status"])
                self.assertNotIn("PRIVATE", json.dumps(details))
                capture.assert_not_called()

    def test_second_reverse_failure_cleans_only_the_owned_first_mapping(self):
        """Exhausting the second mapping preserves evidence and cleans only the owned first mapping."""
        bindings, removed = [], []

        def adb(binary, serial, *args, **options):
            """Reject every second-mapping candidate while allowing bounded mapping diagnostics and owned cleanup."""
            if args[:3] == ("shell", "getprop", "ro.kernel.qemu"):
                return "1"
            if args[:4] == ("shell", "pm", "list", "packages"):
                return "package:" + device_runner.APP
            if args[:2] == ("reverse", "--no-rebind"):
                bindings.append(args[2])
                if len(bindings) > 1:
                    raise subprocess.CalledProcessError(1, [], stderr="cannot bind listener: Address already in use")
            elif args == ("reverse", "--list"):
                return ""
            elif args[:2] == ("reverse", "--remove"):
                removed.append(args[2])
            else:
                raise AssertionError("Unexpected operation after reverse failure")
            return ""

        with tempfile.TemporaryDirectory() as root, patch.object(device_runner, "adb_command", side_effect=adb), \
                patch.object(device_runner, "wait_for_ledger_completion", return_value=([], False)):
            output = Path(root) / "report.json"
            with self.assertRaises(RuntimeError):
                device_runner.run("adb", "emulator-5554", Path(root) / "server", output)
            report = json.loads(output.read_text())
            self.assertEqual(5, len(bindings))
            self.assertEqual([
                {"attempts": 1, "occupied_ports": 0, "status": "admitted"},
                {"attempts": 4, "occupied_ports": 4, "status": "exhausted"},
            ], report["reverse_admission"])
            self.assertEqual({"role": "relay", "owned_success_count_before_attempt": 1}, report["reverse_binding"])
            self.assertEqual("reverse-address-in-use", report["failure_diagnostics"]["subprocess_status"])
            self.assertEqual(bindings[:1], removed)
            self.assertFalse(report["qualified"])


if __name__ == "__main__":
    unittest.main()
