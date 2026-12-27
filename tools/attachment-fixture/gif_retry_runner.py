"""Run MED-099 on an already installed, isolated debug pair with generated accounts only."""

import argparse

from device_runner import APP, adb_command
from media_lifecycle_runner import failure_kind, passed

TEST = "dev.ipf.whitenoise.android.ui.conversation.media.HeldGifRetryDeviceTest"
CASES = ("growingAlbumTileDoesNotDownloadAgain", "largerDisplaySizeDoesNotDownloadAgain")
MANAGED = "dev.ipf.whitenoise.android.preview.pr900000"
PACKAGES = (APP, "dev.ipf.whitenoise.android.dev.pr6462", MANAGED)


def run_case(serial, package, case):
    """The managed lane selects a literal method. Debug pairs require a separate fixture opt-in."""
    extras = () if package == MANAGED else ("-e", "allowControlledAttachmentProbe", "true")
    result = adb_command(
        "adb", serial, "shell", "am", "instrument", "--user", "current", "-w", "-r",
        "-e", "class", f"{TEST}#{case}", *extras,
        package + ".test/androidx.test.runner.AndroidJUnitRunner",
    )
    if not passed(result) or "INSTRUMENTATION_STATUS_CODE: 0" not in result:
        raise RuntimeError(f"{case} failed or skipped ({failure_kind(result) or 'skipped'})")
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
