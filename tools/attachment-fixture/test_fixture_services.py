"""Check fixture ownership through the matrix runner without a device or sockets."""

import json
import unittest
from unittest.mock import Mock, patch

import matrix_runner


class FixtureServicesTest(unittest.TestCase):
    """Keep partial startup and failed reverse cleanup visible in the runner's redacted report."""

    def setUp(self):
        """Simulate an installed fixture and two independently started loopback services."""
        self.blob = Mock(server_port=7001)
        self.relay = Mock(port=7002)
        self.adb = Mock(side_effect=self.command)
        self.fail_on = set()

    def command(self, adb, serial, *args):
        """Refuse only the specified ADB operations."""
        if args in self.fail_on:
            raise OSError("simulated failure")
        if args[-1] == "ro.kernel.qemu":
            return "1"
        if args[-1] == matrix_runner.APP:
            return "package:" + matrix_runner.APP
        return ""

    def run_failed_probe(self):
        """End the probe before measurements and collect its report and reverse commands."""
        output = Mock()
        with patch.object(matrix_runner, "FixtureServer", return_value=self.blob), \
                patch.object(matrix_runner, "FixtureRelay", return_value=self.relay), \
                patch.object(matrix_runner, "adb_command", self.adb), \
                patch.object(matrix_runner, "run_profile", side_effect=OSError), \
                self.assertRaisesRegex(RuntimeError, "matrix failed"):
            matrix_runner.run("adb", "emulator-5554", None, output)
        self.blob.server_close.assert_called_once_with()
        self.relay.server_close.assert_called_once_with()
        report = json.loads(output.write_text.call_args.args[0])
        self.assertFalse(report["qualified"])
        return report, [c.args[2:] for c in self.adb.call_args_list if c.args[2] == "reverse"]

    def test_second_thread_start_failure(self):
        """Shut down and join only the service that started, closing both listening sockets."""
        first, second = Mock(), Mock()
        second.start.side_effect = OSError
        with patch("threading.Thread", side_effect=[first, second]):
            report, commands = self.run_failed_probe()
        self.assertEqual(commands, [])
        self.assertFalse(report["reverse_cleanup_failed"])
        self.blob.shutdown.assert_called_once_with()
        self.relay.shutdown.assert_not_called()
        first.join.assert_called_once_with(5)
        second.join.assert_not_called()

    def test_second_port_in_use(self):
        """A rejected reverse binding belongs to someone else and must survive cleanup."""
        self.fail_on.add(("reverse", "--no-rebind", "tcp:7002", "tcp:7002"))
        report, commands = self.run_failed_probe()
        self.assertFalse(report["reverse_cleanup_failed"])
        self.assertEqual(commands, [
            ("reverse", "--no-rebind", "tcp:7001", "tcp:7001"),
            ("reverse", "--no-rebind", "tcp:7002", "tcp:7002"),
            ("reverse", "--remove", "tcp:7001"),
        ])

    def test_failed_removal_still_releases_the_other_port(self):
        """Cleanup failure is recorded even when the subsequent removal succeeds."""
        self.fail_on.add(("reverse", "--remove", "tcp:7001"))
        report, commands = self.run_failed_probe()
        self.assertTrue(report["reverse_cleanup_failed"])
        self.assertEqual(commands[-2:], [("reverse", "--remove", "tcp:7001"), ("reverse", "--remove", "tcp:7002")])
        self.blob.shutdown.assert_called_once_with()
        self.relay.shutdown.assert_called_once_with()
