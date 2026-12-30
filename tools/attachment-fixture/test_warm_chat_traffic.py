"""Evidence validation for host-controlled receiver traffic measurements."""

import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

from warm_chat_traffic import await_quiet, provenance, require_isolation, save_report, uid_delta, verify, window


def sample():
    """A single synthetic cold image with an idle retained read."""
    return {"image_bytes": 512,
            "cold": {"http": {"heads": 0, "gets": 1, "body": 528}, "websocket": {"rx": 12, "tx": 10},
                     "uid": {"rx": 623, "tx": 63}},
            "warm": {"http": {"heads": 0, "gets": 0, "body": 0}, "websocket": {"rx": 6, "tx": 2},
                     "uid": {"rx": 6, "tx": 8}}}


class WarmTrafficTest(unittest.TestCase):
    """The HTTP, WebSocket and UID layers must never substitute for each other."""

    @patch("warm_chat_traffic.subprocess.check_output", return_value="fixture-revision")
    def test_provenance_covers_the_invite_filter(self, _checkout):
        """Changing the setup exclusion filter must invalidate the recorded fixture identity."""
        shell = Mock(side_effect=["package:/data/a.apk", "a" * 64, "package:/data/b.apk", "b" * 64])
        expected = hashlib.sha256(Path(__file__).with_name("invite_setup.py").read_bytes()).hexdigest()
        self.assertEqual(expected, provenance(shell)["fixture_sha256"]["invite_setup.py"])

    @patch("warm_chat_traffic.time.sleep")
    def test_wait_for_quiet_is_bounded(self, sleep):
        """A late subscription restarts the idle interval. Never hide a noisy fixture."""
        relay, ledger = Mock(), Mock()
        ledger.snapshot.return_value = []
        relay.payload_snapshot.side_effect = [1, 2, 2, 2]
        await_quiet(relay, ledger, 2)
        self.assertEqual(3, sleep.call_count)
        relay.payload_snapshot.side_effect = range(10)
        with self.assertRaises(ValueError):
            await_quiet(relay, ledger, 2)

    def test_offline_android_keeps_its_sink_and_local_addresses(self):
        """Local delivery is safe, any reachable subnet or uplink must fail."""
        require_isolation("default dev dummy0 table 1002\nlocal 10.0.2.15 dev eth0 table local scope host\n"
                          "127.0.0.0/8 dev lo scope link\nmulticast ff00::/8 dev dummy0 table local")
        for external in ("default dev wlan0", "fe80::/64 dev wlan0", "10.0.2.0/24 dev eth0", "default dev dummy01"):
            with self.assertRaises(ValueError):
                require_isolation(external)

    def test_strict_lane_requires_a_cold_positive(self):
        """A zero warm count means nothing on an unmeasured loopback path."""
        verify(sample(), 8, True)
        for received, sent in ((0, 1), (527, 30), (1000, 0)):
            data = sample()
            data["cold"]["uid"] = {"rx": received, "tx": sent}
            with self.assertRaises(ValueError):
                verify(data, 8, True)
            self.assertEqual({"unavailable": "cold-path-mismatch"}, data["warm"]["uid"])

    def test_warm_head_is_a_request_even_without_a_body(self):
        """A cached image must not need a server metadata check on reopen."""
        data = sample()
        counters = {"start": {"ms": 1, "rx": 10, "tx": 10}, "end": {"ms": 2, "rx": 16, "tx": 18}}
        data["warm"] = window({"ns": 1, "rx": 0, "tx": 0}, {"ns": 2, "rx": 0, "tx": 0},
                              counters, [{"kind": "head", "seq": 9}])
        self.assertEqual({"heads": 1, "gets": 0, "body": 0}, data["warm"]["http"])
        with self.assertRaisesRegex(ValueError, "warm acquisition"):
            verify(data, 8, True)

    def test_failed_budget_still_labels_uid_counters(self):
        """The failed report must distinguish a missing positive control from measured zeros."""
        data = sample()
        for phase in ("cold", "warm"):
            data[phase]["uid"] = {"rx": 0, "tx": 0}
        with self.assertRaisesRegex(ValueError, "warm relay payload over budget"):
            verify(data, 7, True)
        self.assertEqual({"unavailable": "path-mismatch"}, data["cold"]["uid"])
        self.assertEqual({"unavailable": "cold-path-mismatch"}, data["warm"]["uid"])

    def test_failed_cold_control_invalidates_saved_uid_comparison(self):
        """No GET or a partial transfer cannot establish that a warm zero was measured."""
        for field, value in (("gets", 0), ("gets", 2), ("body", 527), ("body", 0)):
            with self.subTest(field=field, value=value), tempfile.TemporaryDirectory() as root:
                data = sample()
                data.update(warm_limit=8, require_uid=False)
                data["cold"]["http"][field] = value
                data["warm"]["uid"] = {"rx": 0, "tx": 0}
                path = Path(root) / "failed.json"
                with self.assertRaisesRegex(ValueError, "one cold ciphertext"):
                    save_report(data, path)
                saved = json.loads(path.read_text())
                self.assertFalse(saved["passed"])
                self.assertEqual({"unavailable": "invalid-control"}, saved["cold"]["uid"])
                self.assertEqual({"unavailable": "cold-invalid-control"}, saved["warm"]["uid"])
                self.assertEqual(data["cold"]["http"], saved["cold"]["http"])

    def test_missing_tally_body_and_warm_budget(self):
        """Drop each required layer or introduce an unexpected request."""
        for phase in ("cold", "warm"):
            for field in ("http", "websocket", "uid"):
                data = sample()
                del data[phase][field]
                with self.assertRaises(KeyError):
                    verify(data, 8, True)
        data = sample()
        del data["warm"]
        with self.assertRaises(KeyError):
            verify(data, 8, True)
        data = sample()
        data["warm"]["http"]["gets"] = 1
        with self.assertRaises(ValueError):
            verify(data, 8, False)
        with self.assertRaises(ValueError):
            verify(sample(), 7, True)

    def test_unsupported_and_reset_are_explicit(self):
        """Do not manufacture counters for an unsupported or reset UID."""
        start = {"rx": 20, "tx": 5}
        for tx, reason in ((-1, "unsupported"), (4, "reset")):
            self.assertEqual({"unavailable": reason}, uid_delta(start, {"rx": 60, "tx": tx}))

    def test_complete_phase_and_timing(self):
        """The body must be attributable to this window and the counters must increase."""
        before, after = {"rx": 30, "tx": 5, "ns": 1}, {"rx": 38, "tx": 12, "ns": 2}
        counters = {"start": {"ms": 10, "rx": 10, "tx": 10}, "end": {"ms": 30, "rx": 616, "tx": 60}}
        events = [{"kind": "get", "seq": 9}, {"kind": "body_bytes", "request": 9, "value": 528},
                  {"kind": "complete", "request": 9}]
        result = window(before, after, counters, events)
        self.assertEqual({"rx": 8, "tx": 7}, result["websocket"])
        self.assertEqual({"rx": 606, "tx": 50}, result["uid"])
        self.assertEqual({"heads": 0, "gets": 1, "body": 528}, result["http"])
        for invalid in (events[1:], events[:-1]):
            with self.assertRaises(ValueError):
                window(before, after, counters, invalid)
        with self.assertRaises(ValueError):
            window(after, before, counters, events)
