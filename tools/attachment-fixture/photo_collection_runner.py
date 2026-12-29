"""Exercise failed collection sends and their retry through the production conversation on one disposable emulator."""

import argparse
from pathlib import Path
import subprocess
import tempfile
import threading

from device_runner import APP, adb_command
from fixture_relay import FixtureRelay
from fixture_server import FixtureServer, Handler


TEST_CLASS = "dev.ipf.whitenoise.android.ui.conversation.media.AttachmentCollectionJourneyAndroidTest"
METHODS = (
    "retriesBeforeFirstPhotoAfterReturning",
    "retriesOnlyTheUnsentPhotoAfterReturning",
    "identifiesAnUnavailableSourceAfterReturning",
    "promptsForPdfConsentAfterClosingTimelineDetails",
    "sendsEveryOtherFileWhenTwoOfThirteenFail",
)
# Turns the emulator's Wi-Fi and mobile data off and on, so it runs only when named with --method.
NETWORK_METHODS = ("remainingFilesWaitForTheConnection",)
REJECT_FILES = "/__reject-files/"


def rejected_file(server, size):
    """Number each distinct upload size in arrival order and say whether that file is on the rejected list.

    A client that repeats an upload sends the same size again, so a rejected file stays rejected across its retries.
    """
    with server.upload_lock:
        ordinal = server.upload_sizes.setdefault(size, len(server.upload_sizes) + 1)
        return ordinal in server.rejected_files


class PhotoRecoveryHandler(Handler):
    """Refuse uploads after the selected initial successes, without interrupting relay delivery."""

    def do_POST(self):
        """Set the upload budget for the next fixture scenario only."""
        if self.path == "/__hold-uploads":
            self.server.upload_ready.clear()
            self.reply(200, {})
        elif self.path in ("/__fail-uploads-after/0", "/__fail-uploads-after/1", "/__allow-uploads"):
            with self.server.upload_lock:
                self.server.remaining_uploads = (
                    None if self.path == "/__allow-uploads" else int(self.path[-1])
                )
                self.server.rejected_files = frozenset()
            self.server.upload_ready.set()
            self.reply(200, {})
        elif self.path.startswith(REJECT_FILES):
            numbers = self.path.removeprefix(REJECT_FILES).split(",")
            if not all(number.isdigit() for number in numbers):
                self.reply(400, {})
                return
            with self.server.upload_lock:
                self.server.rejected_files = frozenset(int(number) for number in numbers)
                self.server.upload_sizes = {}
            self.reply(200, {})
        else:
            super().do_POST()

    def do_PUT(self):
        """Fail the transport before reading any blocked upload body."""
        if self.path == "/upload":
            if not self.server.upload_ready.wait(45):
                self.close_connection = True
                self.reply(503, {})
                return
            with self.server.upload_lock:
                remaining = self.server.remaining_uploads
                if remaining is not None and remaining > 0:
                    self.server.remaining_uploads -= 1
            size = self.headers.get("Content-Length", "")
            if remaining == 0 or rejected_file(self.server, size):
                self.close_connection = True
                self.reply(503, {})
                return
        super().do_PUT()


def instrument(adb, serial, reports, methods):
    """Keep the app installed and run the explicitly selected collection methods."""
    ports = []
    with tempfile.TemporaryDirectory(prefix="wn-photo-recovery-") as directory:
        blob = FixtureServer(Path(directory))
        blob.RequestHandlerClass = PhotoRecoveryHandler
        blob.upload_lock = threading.Lock()
        blob.upload_ready = threading.Event()
        blob.upload_ready.set()
        blob.remaining_uploads = None
        blob.rejected_files = frozenset()
        blob.upload_sizes = {}
        relay = FixtureRelay()
        threads = []
        try:
            for service, port in ((blob, blob.server_port), (relay, relay.port)):
                thread = threading.Thread(target=service.serve_forever, daemon=True)
                thread.start()
                threads.append((service, thread))
                adb_command(adb, serial, "reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}")
                ports.append(port)
            report = subprocess.run(
                [
                    adb, "-s", serial, "shell", "am", "instrument", "-w",
                    "-e", "class", ",".join(f"{TEST_CLASS}#{method}" for method in methods),
                    "-e", "photoCollectionRecovery", "true",
                    "-e", "fixtureBlobPort", str(blob.server_port),
                    "-e", "fixtureRelayPort", str(relay.port),
                    APP + ".test/androidx.test.runner.AndroidJUnitRunner",
                ],
                text=True,
                capture_output=True,
                timeout=450,
                check=False,
            )
            reports.write_text(report.stdout + report.stderr)
            expected = f"OK ({len(methods)} {'test' if len(methods) == 1 else 'tests'})"
            if report.returncode or expected not in report.stdout:
                lines = set(report.stdout.splitlines())
                failed = [
                    method for method in METHODS + NETWORK_METHODS
                    if method in methods and f"Error in {method}({TEST_CLASS}):" in lines
                ]
                summary = f"Failed methods: {', '.join(failed)}." if failed else "No named method failure was reported."
                raise RuntimeError(f"Photo collection recovery did not pass. {summary} See {reports}")
        finally:
            blob.upload_ready.set()
            for port in ports:
                adb_command(adb, serial, "reverse", "--remove", f"tcp:{port}")
            for service, thread in threads:
                service.shutdown()
                thread.join(5)
            blob.server_close()
            relay.server_close()


def main():
    """Run only on an emulator with the isolated measurement APK pair already installed."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--report", required=True, type=Path)
    parser.add_argument("--method", action="append", choices=METHODS + NETWORK_METHODS)
    args = parser.parse_args()
    if (not args.serial.startswith("emulator-")
            or adb_command(args.adb, args.serial, "shell", "getprop", "ro.kernel.qemu").strip() != "1"):
        parser.error("a disposable emulator is required")
    instrument(args.adb, args.serial, args.report, args.method or METHODS)
    print(f"Photo collection recovery passed. Report at {args.report}")


if __name__ == "__main__":
    main()
