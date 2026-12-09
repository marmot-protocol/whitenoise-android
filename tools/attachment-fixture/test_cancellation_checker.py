"""Regression tests for the independently enforced native cancellation evidence gate."""

import copy
import unittest

from cancellation_checker import check_cancellation

ENVIRONMENT = {"api": "30", "abi": "arm64-v8a"}


class CancellationCheckerTest(unittest.TestCase):
    """Successful callbacks cannot conceal an open socket, repeated requests or missing exact-byte retry."""

    def setUp(self):
        """Use distinct request and terminal event identities with a full quiet interval."""
        self.metrics = [
            {"phase": "held-body-cancellation", "success": True, "ack_elapsed_ms": 10,
             "socket_close_elapsed_ms": 20, "quiet_seconds": 30, "ordinary_terminal_joins": 10, "active_joins": 10,
             "deliberate_retry_exact_bytes": True, "no_work_cancel_confirmed": True},
            {"phase": "held-body-cancellation-overall", "success": True, "elapsed_ms": 31000,
             "java_peak_bytes": 10_000_000, "native_peak_bytes": 80_000_000},
        ]
        self.events = []
        for kind, request, value, at_ns in (
            ("upload", None, 1040, 0), ("upload_bytes", 1, 1040, 0), ("upload_complete", 1, 0, 0),
            ("get", None, 0, 1_000_000), ("body_bytes", 4, 1024, 2_000_000),
            ("held", 4, 1024, 3_000_000), ("cancel_marker", None, 0, 4_000_000),
            ("disconnect", 4, 0, 24_000_000), ("release_acquisition", None, 0, 30_024_000_000),
            ("get", None, 0, 30_025_000_000), ("body_bytes", 10, 1040, 30_026_000_000),
            ("complete", 10, 0, 30_027_000_000),
        ):
            self.events.append({"seq": len(self.events) + 1, "kind": kind, "request": request,
                                "value": value, "at_ns": at_ns, "fixture": "upload-test"})

        self.events.extend([
            {"kind": "range_offset", "request": 4, "value": 0},
            {"kind": "status", "request": 4, "value": 200},
            {"kind": "range_offset", "request": 10, "value": 0},
            {"kind": "status", "request": 10, "value": 200},
        ])

    def check(self, metrics=None, events=None):
        """Exercise the same checker called by the Android fixture runner."""
        return check_cancellation(self.metrics if metrics is None else metrics,
                                  self.events if events is None else events, ENVIRONMENT, ENVIRONMENT)

    def test_complete_independent_evidence_passes(self):
        result = self.check()
        self.assertTrue(result["passed"])
        self.assertEqual(result["retry_transfer"], "restarted")

    def test_valid_range_from_zero_is_a_full_restart(self):
        """A partial-content response can still transfer the full ciphertext from zero."""
        self.events[-1]["value"] = 206
        self.assertEqual(self.check()["retry_transfer"], "restarted")

    def test_retry_can_resume_from_a_retained_ciphertext_prefix(self):
        """A partial response must deliver exactly the suffix after the proven prefix."""
        self.events[10]["value"] = 16
        self.events[-2]["value"] = 1024
        self.events[-1]["value"] = 206
        result = self.check()
        self.assertTrue(result["passed"])
        self.assertEqual(result["retry_transfer"], "resumed")

    def test_truncated_or_unproven_retry_body_cannot_pass(self):
        """An exact-byte instrumentation callback cannot replace contradictory wire evidence."""
        for offset, status, body_length in [(0, 200, 1039), (0, 503, 1040), (1025, 206, 15), (1024, 206, 17)]:
            with self.subTest(offset=offset, status=status, body_length=body_length):
                events = copy.deepcopy(self.events)
                events[10]["value"] = body_length
                events[-2]["value"] = offset
                events[-1]["value"] = status
                result = self.check(events=events)
                self.assertFalse(result["passed"])
                self.assertIsNone(result["retry_transfer"])

    def test_held_prefix_and_retry_must_belong_to_the_uploaded_fixture(self):
        """An unrelated held body or a nonzero first offset cannot prove reuse."""
        for kind, field, value in (
            ("held", "request", 10), ("held", "fixture", "unrelated"),
            ("range_offset", "value", 1), ("upload_complete", "fixture", "unrelated"),
        ):
            with self.subTest(kind=kind, field=field):
                events = copy.deepcopy(self.events)
                next(event for event in events if event["kind"] == kind)[field] = value
                self.assertFalse(self.check(events=events)["passed"])

    def test_slow_ack_or_socket_close_fails(self):
        for field in ("ack_elapsed_ms", "socket_close_elapsed_ms"):
            with self.subTest(field=field):
                metrics = copy.deepcopy(self.metrics)
                metrics[0][field] = 5001
                self.assertFalse(self.check(metrics=metrics)["passed"])

    def test_memory_ceiling_is_enforced(self):
        self.metrics[1]["native_peak_bytes"] = 128 * 1024**2 + 1
        self.assertFalse(self.check()["passed"])

    def test_callback_without_server_disconnect_fails(self):
        events = [e for e in self.events if e["kind"] != "disconnect"]
        self.assertFalse(self.check(events=events)["passed"])

    def test_hidden_request_during_quiet_interval_fails(self):
        self.events.append({"seq": 13, "kind": "get", "request": None, "value": 0, "at_ns": 100_000_000})
        self.assertFalse(self.check()["passed"])

    def test_claimed_quiet_interval_needs_server_time(self):
        self.events[8]["at_ns"] = 29_024_000_000
        self.assertFalse(self.check()["passed"])

    def test_missing_no_work_cancellation_proof_cannot_qualify(self):
        """The physical held-body fixture also proves cancellation before admission without starting HTTP."""
        del self.metrics[0]["no_work_cancel_confirmed"]
        self.assertFalse(self.check()["passed"])

    def test_missing_join_proof_cannot_qualify(self):
        """A passed cancel/retry alone cannot claim active and terminal joins avoided acquisition."""
        for key in ("active_joins", "ordinary_terminal_joins"):
            with self.subTest(key=key):
                metrics = copy.deepcopy(self.metrics)
                del metrics[0][key]
                self.assertFalse(self.check(metrics=metrics)["passed"])

    def test_wrong_completed_request_cannot_pass(self):
        next(event for event in self.events if event["kind"] == "complete")["request"] = 4
        self.assertFalse(self.check()["passed"])

    def test_missing_or_invalid_measurement_fails(self):
        for value in (None, True, float("nan"), float("inf"), -1):
            with self.subTest(value=value):
                metrics = copy.deepcopy(self.metrics)
                metrics[0]["ack_elapsed_ms"] = value
                self.assertFalse(self.check(metrics=metrics)["passed"])


if __name__ == "__main__":
    unittest.main()
