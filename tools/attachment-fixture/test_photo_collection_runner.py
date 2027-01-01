"""Check that the fixture reports selected failed methods without exposing device output."""

from pathlib import Path
import subprocess
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import photo_collection_runner as runner


class PhotoCollectionRunnerTest(unittest.TestCase):
    def test_a_rejected_file_stays_rejected_when_the_client_repeats_its_upload(self):
        """Count files by their distinct sizes, so a repeated upload is the same file and not the next one."""
        server = SimpleNamespace(upload_lock=threading.Lock(), upload_sizes={}, rejected_files=frozenset({2}))
        arrivals = ["100", "200", "200", "200", "300", "200"]
        rejected = [runner.rejected_file(server, size) for size in arrivals]
        self.assertEqual([False, True, True, True, False, True], rejected)

    def test_only_selected_failures_reach_the_error_message(self):
        """Keep the detailed instrumentation output in the report artifact."""
        selected, unselected, *_ = runner.METHODS
        transcript = (
            f"Error in {selected}({runner.TEST_CLASS}):\r\n"
            "java.lang.AssertionError: private instrumentation detail\r\n"
            f"Error in {unselected}({runner.TEST_CLASS}):\r\n"
            f"Error in privateMethod({runner.TEST_CLASS}):\r\n"
            "Tests run: 1,  Failures: 1\r\n"
        )
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "report.txt"
            with patch.object(runner, "adb_command"), patch.object(
                runner.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, stdout=transcript, stderr="")
            ):
                with self.assertRaises(RuntimeError) as error:
                    runner.instrument("adb", "emulator-5554", report, [selected])
            self.assertIn(f"Failed methods: {selected}.", str(error.exception))
            self.assertNotIn(unselected, str(error.exception))
            self.assertNotIn("private instrumentation detail", str(error.exception))
            self.assertNotIn("privateMethod", str(error.exception))
            self.assertEqual(transcript, report.read_bytes().decode())
