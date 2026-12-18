"""Run the background receipt fixture (#3308) on a disposable emulator in two Android processes; failed attempts
stay in the report."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import threading
import time
import uuid

from apk_recreation_runner import CRASH_MARKERS, release_held_body, result_lines
from budget_checker import PROFILES
from device_runner import APP, adb_command
from fixture_relay import FixtureRelay
from fixture_server import FixtureServer
from media_lifecycle_runner import failure_kind, metrics_of, passed
from background_receipt_checker import check_background_receipt
from background_receipt_wifi import WifiAssociation, WifiSetupError

TEST = ("dev.ipf.whitenoise.android.media.IncomingAttachmentBackgroundDownloadAndroidTest"
        "#receivedMediaDownloadsInTheBackgroundUnderItsOwnPolicy")
INSTRUMENT_TIMEOUT_SECONDS = 900
DISCONNECT_WAIT_SECONDS = 15
STAGES = ("main", "resume")
# The closed wait names and failure reasons BackgroundReceiptFixtureWaits.kt reports; anything else stays unnamed.
WAIT_LABELS = frozenset({
    "image-ready", "network-work-queued", "network-work-succeeded", "stopped-work-enqueued", "resumed-work",
    "host-policy", "native-approval", "activities-stopped", "album-ready", "ledger", "wifi-snapshot", "durable-owner",
})
WAIT_FAILURES = frozenset({
    "expired", "work-finished-unsuccessfully", "resumed-runs-exhausted",
    "pause-demand-count", "pause-too-short", "pause-retry-missing", "pause-recovery-attempt",
})


def instrument(adb, serial, ports, stage, session, wifi_ssid_hex, pause_first_resume=False):
    """Run one fixture process for [stage] on the preserved [session]; the main stage ends in a crash by design."""
    if stage not in STAGES:
        raise ValueError("unknown fixture stage")
    command = [
        adb, "-s", serial, "shell", "am", "instrument", "-w", "-r",
        "-e", "class", TEST, "-e", "allowControlledAttachmentProbe", "true",
        "-e", "fixtureBlobPort", str(ports[0]), "-e", "fixtureRelayPort", str(ports[1]),
        "-e", "fixtureBackgroundStage", stage, "-e", "fixtureRestartSession", session,
        "-e", "fixtureWifiSsidHex", wifi_ssid_hex,
    ]
    if pause_first_resume and stage == "resume":
        command.extend(["-e", "fixturePauseFirstResume", "true"])
    command.append(APP + ".test/androidx.test.runner.AndroidJUnitRunner")
    return subprocess.run(command, check=False, capture_output=True, text=True,
                          timeout=INSTRUMENT_TIMEOUT_SECONDS).stdout


def wait_failure(output):
    """The last wait the fixture reported as failed, as closed names and a bounded duration, or None."""
    rows = [m for m in metrics_of(output) if m.get("phase") == "background-receipt-wait-failed"]
    if not rows:
        return None
    wait, reason, bound = rows[-1].get("wait"), rows[-1].get("reason"), rows[-1].get("bound_ms")
    bounded = (isinstance(bound, int) and not isinstance(bound, bool)
               and 0 <= bound <= INSTRUMENT_TIMEOUT_SECONDS * 1000)
    return {"wait": wait if isinstance(wait, str) and wait in WAIT_LABELS else "unlisted",
            "reason": reason if isinstance(reason, str) and reason in WAIT_FAILURES else "unlisted",
            "bound_ms": bound if bounded else None}


def failure_diagnostics(output):
    """Keep a closed failure category and allowlisted fixture line numbers, never stack messages or identities."""
    frames = re.findall(
        r"^\s*at dev\.ipf\.whitenoise\.android\.media\."
        r"IncomingAttachmentBackgroundDownloadAndroidTest(?:\$[\w$]+)?\.[\w$]+"
        r"\(IncomingAttachmentBackgroundDownloadAndroidTest\.kt:(\d{1,5})\)$",
        output, re.MULTILINE,
    )
    result = {"kind": failure_kind(output), "fixture_lines": sorted({int(line) for line in frames})[:6]}
    # Suspend helper frames may omit the owning test frame; keep only these closed fixture boundaries.
    allowed = {"AndroidAttachmentFixtureSender": "sender-publication",
               "MediaLifecycleAttachmentProbe": "receiver-projection",
               "BackgroundReceiptFixtureSupport": "network-policy"}
    boundaries = []
    for source, label in allowed.items():
        lines = re.findall(
            rf"^\s*at dev\.ipf\.whitenoise\.android\.media\.{source}(?:Kt)?(?:\$[\w$]+)?"
            rf"\.[\w$]+\({source}\.kt:(\d{{1,5}})\)$", output, re.MULTILINE,
        )
        boundaries.extend({"boundary": label, "line": int(line)} for line in set(lines))
    if boundaries:
        result["boundary_lines"] = sorted(boundaries, key=lambda row: (row["boundary"], row["line"]))[:6]
    # A timeout's stack can hold no fixture frame at all, so the fixture names the wait that failed.
    failed_wait = wait_failure(output)
    if failed_wait is not None:
        result["wait_failure"] = failed_wait
    return result


def ended_abruptly(output):
    """The main stage handed off a stopped download: no pass, a crash marker and the held row.

    A crash with no held row is some other failure and must never be mistaken for the hand-off.
    """
    held = any(m.get("phase") == "background-receipt-held" for m in metrics_of(output))
    return not passed(output) and held and any(marker in output for marker in CRASH_MARKERS)


def held_request_ended(events):
    """Whether the held acquisition itself, matched by its request id, ended after the last platform stop marker."""
    stops = [e["seq"] for e in events if e["kind"] == "platform_stop_marker"]
    held = {e["request"] for e in events if e["kind"] == "held"}
    ended = ("disconnect", "hold_timeout")
    return bool(stops) and any(
        e["kind"] in ended and e["seq"] > stops[-1] and e["request"] in held for e in events
    )


def await_held_disconnect(server, start, timeout=DISCONNECT_WAIT_SECONDS):
    """Wait for the ended process's held request to end after the platform stop, so no two acquisitions overlap."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        events = server.ledger.snapshot()[start:]
        if held_request_ended(events):
            return True
        time.sleep(0.05)
    return False


def run(adb, serial, root, output, budget_profile="reference-api30-arm64"):
    """Refuse anything but an emulator, run the fixture once and write a redacted, checked report."""
    if not serial.startswith("emulator-") or budget_profile == "pixel-api37-arm64" or budget_profile not in PROFILES:
        raise ValueError("background receipt fixture requires a disposable emulator and a declared profile")
    if adb_command(adb, serial, "shell", "getprop", "ro.kernel.qemu").strip() != "1":
        raise ValueError("device is not an emulator")
    if f"package:{APP}" not in adb_command(adb, serial, "shell", "pm", "list", "packages", APP).splitlines():
        raise ValueError("install the isolated measurement APK in place before running")
    pause_first_resume = os.environ.get("FIXTURE_SCOPE") == "full-with-receipt-pause"
    server, relay = FixtureServer(root), FixtureRelay()
    report = {"schema": 1, "scope": "android-background-receipt-scheduling", "qualified": False, "metrics": [],
              "stages": [], "pause_first_resume": pause_first_resume}
    start = len(server.ledger.snapshot())
    forwards, threads, started, failure = [], [], [], None
    wifi = None
    try:
        wifi = WifiAssociation(lambda *args, timeout: adb_command(adb, serial, "shell", *args, timeout=timeout))
        for service in (server, relay):
            thread = threading.Thread(target=service.serve_forever, daemon=True)
            thread.start()
            threads.append(thread)
            started.append(service)
        ports = (server.server_port, relay.port)
        wifi_ssid_hex = wifi.prepare(server.server_port)
        report["wifi_setup"] = {"advertised_open_ap_selected": True, "radio_enabled": True}
        for port in ports:
            adb_command(adb, serial, "reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}")
            forwards.append(port)
        session = str(uuid.uuid4())
        main_output = instrument(adb, serial, ports, "main", session, wifi_ssid_hex)
        report["metrics"] += metrics_of(main_output)
        report["process_ended_abruptly"] = ended_abruptly(main_output)
        report["stages"].append({"stage": "main", "passed": report["process_ended_abruptly"],
                                 "instrumentation": result_lines(main_output),
                                 "failure": (None if report["process_ended_abruptly"]
                                             else failure_diagnostics(main_output))})
        if report["process_ended_abruptly"]:
            release_held_body(server)
            report["interrupted_acquisition_ended"] = await_held_disconnect(server, start)
            if report["interrupted_acquisition_ended"]:
                resume_output = instrument(adb, serial, ports, "resume", session, wifi_ssid_hex, pause_first_resume)
                report["metrics"] += metrics_of(resume_output)
                report["stages"].append({"stage": "resume", "passed": passed(resume_output),
                                         "instrumentation": result_lines(resume_output),
                                         "failure": None if passed(resume_output) else failure_diagnostics(resume_output)})
            else:
                # A resume that overlapped the still-open interrupted request would contaminate the restart
                # experiment, so the attempt stops here and keeps its failed report.
                report["stages"].append({"stage": "resume", "passed": False, "skipped": "held_request_still_open"})
        report["instrumentation_passed"] = (len(report["stages"]) == 2 and all(s["passed"] for s in report["stages"])
                                            and report.get("interrupted_acquisition_ended", False))
        report["environment"] = {
            "api": adb_command(adb, serial, "shell", "getprop", "ro.build.version.sdk").strip(),
            "abi": adb_command(adb, serial, "shell", "getprop", "ro.product.cpu.abi").strip(),
        }
    except (subprocess.SubprocessError, OSError, ValueError) as error:
        failure = error
        report["failure_class"] = type(error).__name__
        if isinstance(error, WifiSetupError):
            report["wifi_setup_failure"] = error.reason
            if error.structure is not None:
                report["wifi_setup_structure"] = error.structure
    finally:
        # Failed and partial attempts stay in the ledger and report; nothing is reset.
        time.sleep(0.5)
        events = server.ledger.snapshot()[start:]
        report["ledger"] = events
        report["http_get_requests"] = sum(e["kind"] == "get" for e in events)
        report["http_upload_requests"] = sum(e["kind"] == "upload" for e in events)
        report["local_network_validation_seen"] = server.network_validation_seen.is_set()
        report["receipt_check"] = check_background_receipt(report["metrics"], events, pause_first_resume)
        report["qualified"] = (report.get("instrumentation_passed", False) and report["receipt_check"]["passed"]
                               and report["local_network_validation_seen"]
                               and report.get("environment") == PROFILES[budget_profile] and failure is None)
        report["deferred"] = ["system-initiated-recreation", "physical-device", "doze", "representative-performance"]
        report["reverse_cleanup_failed"] = False
        for port in forwards:
            try:
                adb_command(adb, serial, "reverse", "--remove", f"tcp:{port}")
            except (subprocess.SubprocessError, OSError):
                report["reverse_cleanup_failed"] = True
        for service in (server, relay):
            if service in started:
                service.shutdown()
            service.server_close()
        for thread in threads:
            thread.join(5)
        report["wifi_cleanup_failed"] = False
        if wifi is not None:
            try:
                wifi.cleanup()
            except (subprocess.SubprocessError, OSError, ValueError) as error:
                report["wifi_cleanup_failed"] = True
                report["wifi_cleanup_failure"] = (error.reason if isinstance(error, WifiSetupError)
                                                  else "command_or_read_failure")
        report["qualified"] = (report["qualified"] and not report["reverse_cleanup_failed"]
                               and not report["wifi_cleanup_failed"])
        output.write_text(json.dumps(report, indent=2) + "\n")
    if failure is not None or not report["qualified"]:
        raise RuntimeError("background receipt fixture failed; see the redacted report, not a closure claim")


def main():
    """Require explicit device and report paths; never install, uninstall or clear an app."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--budget-profile", choices=PROFILES, default="reference-api30-arm64")
    args = parser.parse_args()
    run(args.adb, args.serial, args.root, args.output, args.budget_profile)


if __name__ == "__main__":
    main()
