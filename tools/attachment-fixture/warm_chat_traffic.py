"""Measure a single synthetic chat cold/open pair on a preinstalled, offline fixture."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time

from fixture_relay import FixtureRelay
from fixture_server import FixtureServer
from fixture_services import FixtureServices

APP = "dev.ipf.whitenoise.android.medialatency"
PROBE = "dev.ipf.whitenoise.android.media.WarmChatTrafficTest"
REPO = Path(__file__).resolve().parents[2]
IDLE_SECONDS = 3
WARM_SETTLE_SECONDS = 20
DIRECTIONS = ("rx", "tx")


def nonnegative(value):
    """Reject missing, boolean, negative and fractional counters."""
    if type(value) is not int or value < 0:
        raise ValueError("invalid traffic counter")
    return value


def uid_delta(start, end):
    """Never reinterpret unavailable UID statistics or counter resets as zero traffic."""
    if any(type(row[key]) is not int for row in (start, end) for key in DIRECTIONS):
        raise ValueError("invalid UID counters")
    if any(row[key] < 0 for row in (start, end) for key in DIRECTIONS):
        return {"unavailable": "unsupported"}
    if any(end[key] < start[key] for key in DIRECTIONS):
        return {"unavailable": "reset"}
    return {key: end[key] - start[key] for key in DIRECTIONS}


def window(start, end, sample, events):
    """Keep Android elapsed time, host monotonic time and the three byte layers separate."""
    before, after = sample["start"], sample["end"]
    for a, b in ((start["ns"], end["ns"]), (before["ms"], after["ms"])):
        if nonnegative(b) <= nonnegative(a):
            raise ValueError("empty measurement window")
    frames = {key: nonnegative(end[key] - start[key]) for key in DIRECTIONS}
    gets = [event["seq"] for event in events if event["kind"] == "get"]
    heads = sum(event["kind"] == "head" for event in events)
    bodies = [event for event in events if event["kind"] == "body_bytes"]
    if any(event["request"] not in gets for event in bodies):
        raise ValueError("body crossed phase boundary")
    complete = {e["request"] for e in events if e["kind"] == "complete"}
    if not set(gets).issubset(complete):
        raise ValueError("incomplete HTTP transfer")
    return {
        "host_ns": [start["ns"], end["ns"]],
        "elapsed_ms": [before["ms"], after["ms"]],
        "http": {"heads": heads, "gets": len(gets), "body": sum(nonnegative(e["value"]) for e in bodies)},
        "websocket": frames, "uid": uid_delta(before, after),
    }


def qualify_uid(report):
    """Reject unproven UID counters before a failed measurement can reach the report."""
    cold, warm = report["cold"], report["warm"]
    try:
        expected = nonnegative(report["image_bytes"])
        http = cold["http"]
        nonnegative(http["heads"])
        if not expected or nonnegative(http["gets"]) != 1 or nonnegative(http["body"]) != expected + 16:
            raise ValueError("expected exactly one cold ciphertext")
        uid = cold["uid"]
        if "unavailable" not in uid and (
                nonnegative(uid["rx"]) < http["body"] or nonnegative(uid["tx"]) == 0):
            cold["uid"] = {"unavailable": "path-mismatch"}
    except (ValueError, KeyError, TypeError):
        cold["uid"] = {"unavailable": "invalid-control"}
        warm["uid"] = {"unavailable": "cold-invalid-control"}
        raise
    if "unavailable" in cold["uid"]:
        warm["uid"] = {"unavailable": "cold-" + cold["uid"]["unavailable"]}


def verify(report, budget, require_uid):
    """Require a known transfer before trusting a quiet warm reopen or whole-UID data."""
    qualify_uid(report)
    cold, warm = report["cold"], report["warm"]
    if warm["http"] != {"heads": 0, "gets": 0, "body": 0}:
        raise ValueError("warm acquisition")
    for phase in (cold, warm):
        for key in DIRECTIONS:
            nonnegative(phase["websocket"][key])
    if sum(nonnegative(warm["websocket"][key]) for key in DIRECTIONS) > nonnegative(budget):
        raise ValueError("warm relay payload over budget")
    if require_uid and any("unavailable" in phase["uid"] for phase in (cold, warm)):
        raise ValueError("UID lane lacks a measured positive transfer")


def adb(executable, serial, *args):
    """Use only the selected device and the shared server."""
    return subprocess.check_output([executable, "-s", serial, *args], timeout=20, text=True).strip()


def digest(path):
    """Hash exact inputs without copying user data into the report."""
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def provenance(shell):
    """Check installed APK hashes. The instrumentation verifies the embedded MDK revision."""
    pin = REPO / "app/src/main/marmotkit/MARMOT_VERSION"
    values = dict(line.split("=", 1) for line in pin.read_text().splitlines() if "=" in line)
    hashes = {}
    for package in (APP, APP + ".test"):
        path = shell("pm", "path", package)
        if not re.fullmatch(r"package:/[A-Za-z0-9_./=+~-]+[.]apk", path):
            raise ValueError("expected one installed measurement APK")
        value = shell("sha256sum", path.removeprefix("package:")).split()[0]
        if not re.fullmatch("[a-f0-9]{64}", value):
            raise ValueError("bad installed APK digest")
        hashes[package] = value
    files = [Path(__file__).with_name(name) for name in
             ("warm_chat_traffic.py", "fixture_server.py", "fixture_relay.py", "fixture_services.py", "invite_setup.py")]
    files.append(REPO / "app/src/androidTest/java/dev/ipf/whitenoise/android/media/WarmChatTrafficTest.kt")
    return {"apk_sha256": hashes, "mdk_sha": values["mdk-sha"], "artifact_sha256": values["artifact-sha256"],
            "fixture_sha256": {file.name: digest(file) for file in files},
            "checkout": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True, cwd=REPO).strip()}


def await_quiet(relay, ledger, quiet_seconds):
    """Require a complete idle interval after setup or close, with a bounded settling time."""
    previous = relay.payload_snapshot(), len(ledger.snapshot())
    quiet = 0
    for _ in range(quiet_seconds * 3):
        time.sleep(1)
        current = relay.payload_snapshot(), len(ledger.snapshot())
        quiet = quiet + 1 if previous == current else 0
        if quiet == quiet_seconds:
            return
        previous = current
    raise ValueError("fixture did not settle before measurement")


def drive(services, shell, token, process):
    """Only the host opens and closes a phase. File handshakes never add network payload."""
    def read(name):
        path = "cache/" + token + "/" + name
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline and process.poll() is None:
            result = shell("run-as", APP, "sh", "-c", f"'if test -f {path}; then cat {path}; fi'")
            if result:
                return json.loads(result)
            time.sleep(.1)
        raise ValueError("missing marker " + name)

    def command(name):
        shell("run-as", APP, "touch", "cache/" + token + "/" + name)

    def snapshot():
        return dict(services.relay.payload_snapshot(), ns=time.monotonic_ns())

    result = {"image_bytes": read("ready")["imageBytes"], "idle_seconds": IDLE_SECONDS}
    result["warm_settle_seconds"] = WARM_SETTLE_SECONDS
    ledger = services.server.ledger
    for name in ("cold", "warm"):
        await_quiet(services.relay, ledger, WARM_SETTLE_SECONDS if name == "warm" else IDLE_SECONDS)
        offset = len(ledger.snapshot())
        start = snapshot()
        command(name)
        if read(name + "-loaded") != {"exact": True}:
            raise ValueError("missing retained image")
        time.sleep(IDLE_SECONDS)
        command(name + "-stop")
        sample = read(name + "-done")
        result[name] = window(start, snapshot(), sample, ledger.snapshot()[offset:])
    command("finish")
    return result


def require_isolation(routes):
    """Android keeps a dummy sink and host-only addresses even with all uplinks disabled."""
    for row in routes.splitlines():
        fields = row.split()
        if "dev" not in fields or (fields[0] == "local" and "local" in fields[1:]):
            continue
        interface = fields[fields.index("dev") + 1]
        if interface not in ("lo", "dummy0"):
            raise ValueError("external routes present, use a dedicated offline device")


def run(args):
    """Fail closed if the fixture phone has external routes or instrumentation does not finish."""
    def shell(*parts):
        return adb("adb", args.serial, "shell", *parts)

    def offline():
        for family in ("-4", "-6"):
            routes = shell("ip", family, "route", "show", "table", "all")
            require_isolation(routes)

    offline()
    inputs = provenance(shell)
    runners = [line.split()[0].removeprefix("instrumentation:") for line in
               shell("pm", "list", "instrumentation").splitlines()
               if line.startswith("instrumentation:" + APP + ".test/") and line.endswith("(target=" + APP + ")")]
    if len(runners) != 1 or not re.fullmatch(r"[A-Za-z0-9_.]+/[A-Za-z0-9_.]+", runners[0]):
        raise ValueError("expected a unique fixture runner")
    token = secrets.token_hex(16)
    with tempfile.TemporaryDirectory() as directory:
        services = FixtureServices(FixtureServer(Path(directory)), FixtureRelay(), adb, "adb", args.serial)
        try:
            ports = services.start()
            services.bind(ports)
            command = ["adb", "-s", args.serial, "shell", "am", "instrument", "-w", "-r",
                       "-e", "fixtureTrafficSession", token, "-e", "fixtureMdkSha", inputs["mdk_sha"], "-e", "fixtureBlobPort", str(ports[0]),
                       "-e", "fixtureRelayPort", str(ports[1]), "-e", "class", PROBE,
                       runners[0]]
            with tempfile.TemporaryFile() as log:
                process = subprocess.Popen(command, stdout=log, stderr=log)
                try:
                    report = drive(services, shell, token, process)
                    status = process.wait(timeout=45)
                    log.seek(0)
                    if status or b"OK (1 test)" not in log.read():
                        raise ValueError("instrumentation failed")
                finally:
                    if process.poll() is None:
                        process.terminate()
                        process.wait(timeout=10)
        finally:
            if services.close():
                raise ValueError("reverse binding cleanup failed")
    offline()
    report.update(inputs, warm_limit=args.warm_limit, require_uid=args.require_uid)
    save_report(report, args.output)


def save_report(report, path):
    """Keep failed measurements for diagnosis, including the reason UID counters cannot be used."""
    report["passed"] = False
    try:
        verify(report, report["warm_limit"], report["require_uid"])
        report["passed"] = True
    finally:
        with path.open("x") as output:
            json.dump(report, output, indent=2, sort_keys=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--warm-limit", type=int, required=True)
    parser.add_argument("--require-uid", action="store_true")
    run(parser.parse_args())
