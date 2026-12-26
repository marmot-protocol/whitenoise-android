"""Exercise MED-099 host safeguards without opening a device."""

from contextlib import redirect_stderr
from io import StringIO
import unittest
from unittest import mock

import gif_retry_runner as runner


class GifRetryRunnerTest(unittest.TestCase):
    """Require an explicit device and a complete test result."""

    def test_physical_device_must_match(self):
        """Unconfirmed or mismatched phones must never launch a test."""
        for extra in ([], ["--physical-fixture-serial", "OTHER"]):
            with mock.patch("sys.argv", ["runner", "--serial", "PHONE", *extra]), redirect_stderr(StringIO()), \
                    mock.patch.object(runner, "adb_command", return_value="0"), \
                    mock.patch.object(runner, "run_case") as launch, self.assertRaises(SystemExit):
                runner.main()
            launch.assert_not_called()

    def test_managed_pair_needs_only_the_literal_method(self):
        """The secondary user device lane supplies no ports or opt-in instrumentation extras."""
        package = "dev.ipf.whitenoise.android.preview.pr900000"
        with mock.patch.object(runner, "adb_command", return_value="INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)") as command:
            self.assertIn(package, runner.PACKAGES)
            for case in runner.CASES:
                runner.run_case("PHONE", package, case)
                command.assert_called_with(
                    "adb", "PHONE", "shell", "am", "instrument", "--user", "current", "-w", "-r",
                    "-e", "class", runner.TEST + "#" + case,
                    package + ".test/androidx.test.runner.AndroidJUnitRunner",
                )

    def test_debug_pair_keeps_opt_in_and_refuses_skips(self):
        """A skipped test can still have JUnit's OK footer."""
        with mock.patch.object(runner, "adb_command") as command:
            for case in runner.CASES:
                command.return_value = "INSTRUMENTATION_STATUS_CODE: -4\nOK (1 test)"
                with self.assertRaises(RuntimeError):
                    runner.run_case("PHONE", runner.APP, case)
                command.return_value = "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)"
                runner.run_case("PHONE", runner.APP, case)
                args = command.call_args.args
                self.assertIn(runner.TEST + "#" + case, args)
                self.assertEqual(("allowControlledAttachmentProbe", "true"), args[-3:-1])
                self.assertTrue(args[-1].startswith(runner.APP + ".test/"))
