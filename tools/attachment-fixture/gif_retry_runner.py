"""Run MED-099 on an already installed, isolated debug pair with generated accounts only."""

import argparse
from pathlib import Path
from tempfile import TemporaryDirectory

from device_runner import APP, adb_command
from fixture_relay import FixtureRelay
from fixture_server import FixtureServer
from fixture_services import FixtureServices
from media_lifecycle_runner import failure_kind, passed

TEST = "dev.ipf.whitenoise.android.ui.conversation.media.HeldGifRetryDeviceTest"
CASES = ("growingAlbumTileDoesNotDownloadAgain", "largerDisplaySizeDoesNotDownloadAgain")
PACKAGES = (APP, "dev.ipf.whitenoise.android.dev.pr6462")


def run_case(serial, package, case):
    """Each activity runs in a new process and gets a fresh receiver, ledger and pair of loopback ports."""
    with TemporaryDirectory() as root:
        services = FixtureServices(FixtureServer(Path(root)), FixtureRelay(), adb_command, "adb", serial)
        try:
            ports = services.start()
            services.bind(ports)
            result = adb_command(
                "adb", serial, "shell", "am", "instrument", "-w", "-r",
                "-e", "class", f"{TEST}#{case}", "-e", "allowControlledAttachmentProbe", "true",
                "-e", "fixtureBlobPort", str(ports[0]), "-e", "fixtureRelayPort", str(ports[1]),
                package + ".test/androidx.test.runner.AndroidJUnitRunner",
            )
            if not passed(result) or "INSTRUMENTATION_STATUS_CODE: 0" not in result:
                raise RuntimeError(f"{case} failed or skipped ({failure_kind(result)})")
        finally:
            if services.close():
                raise RuntimeError("Could not release fixture reverse bindings")
    print(f"{case} passed")


def main():
    """Require explicit physical device opt-in. Never install, clear, or remove apps."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--physical-fixture-serial")
    parser.add_argument("--package", choices=PACKAGES, default=APP)
    args = parser.parse_args()
    emulator = adb_command("adb", args.serial, "shell", "getprop", "ro.kernel.qemu").strip() == "1"
    if not emulator and args.physical_fixture_serial != args.serial:
        parser.error("Confirm the physical test device with --physical-fixture-serial")
    if emulator and args.physical_fixture_serial is not None:
        parser.error("Physical test device requested but serial identifies an emulator")
    for case in CASES:
        run_case(args.serial, args.package, case)


if __name__ == "__main__":
    main()
