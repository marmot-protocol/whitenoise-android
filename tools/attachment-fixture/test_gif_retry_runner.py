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

    def test_both_cases_use_fresh_services_and_refuse_skips(self):
        """An assumption failure can still have JUnit's OK footer."""
        with mock.patch.object(runner, "FixtureServices") as services, \
                mock.patch.object(runner, "FixtureServer"), mock.patch.object(runner, "FixtureRelay"), \
                mock.patch.object(runner, "adb_command") as command:
            services.return_value.start.return_value = (4001, 4002)
            services.return_value.close.return_value = False
            for case in runner.CASES:
                command.return_value = "INSTRUMENTATION_STATUS_CODE: -4\nOK (1 test)"
                with self.assertRaises(RuntimeError):
                    runner.run_case("PHONE", runner.APP, case)
                command.return_value = "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)"
                runner.run_case("PHONE", runner.APP, case)
                args = command.call_args.args
                self.assertIn(runner.TEST + "#" + case, args)
                self.assertEqual("PHONE", args[1])
                self.assertTrue(args[-1].startswith(runner.APP + ".test/"))
            self.assertEqual(4, services.call_count)
            self.assertEqual(4, services.return_value.close.call_count)
