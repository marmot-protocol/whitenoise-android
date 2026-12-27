#!/usr/bin/env python3
"""Make Android stop one starting decoder with "start timeout" and report where it filed the exit record (MED-128).

Use it on a disposable emulator after `adb root`:

    python3 scripts/stop_starting_decoder.py <package> <lane>

Lanes: av_analysis (Transcribe), av_playback (Play), automatic_av (a new voice message arrives).

Each run ends with one RESULT line. SEEN (exit code 0) means that this decoder was stopped while it started, that
Android killed exactly this process for it afterwards, and that its record appeared under the app's user ID. ELSEWHERE,
DIFFERENT and ABSENT (exit code 3) are valid kills whose record did not appear there. With every other result (exit
code 1) the run proves nothing, and the line says why. Only one run may own the device. After interruption
or lost adb, end the old helper and reboot the disposable emulator before retrying.
"""
from collections import namedtuple
from datetime import datetime
import re
import secrets
import shlex
import signal
import subprocess
import sys

LANES = ("av_analysis", "av_playback", "automatic_av")
START_WAIT_S = 60  # for the tap or the new message
KILL_WAIT_S = 20  # Android's own limit is 10 seconds
LOOK_S = 90  # the app looks every second for a minute, then every 30 seconds
RESUME_S = 25  # the device itself resumes a process that is still stopped after this time
RECORD_SLACK_S = 2  # between the time in the record and the kill event of the same kill
CLOCK_SLACK_S = 0.5
START_TIMEOUT = "start timeout"
INITIALIZATION_FAILURE = "7"

Event = namedtuple("Event", "time kind pid uid name reason")
Record = namedtuple("Record", "filed_under pid uid name reason text time")

# Runs on the device for at most two seconds, so that an interrupted run cannot stop a decoder much later. It stops only
# a process that has the user ID of the start event, checks the process again afterwards, and leaves a watchdog behind
# that resumes the same process, also when this script or adb is gone by then. The start time tells a reused PID apart.
STOP_COMMAND = r"""
look() {
  state= born= uid=
  read -r line < /proc/$pid/stat || return
  set -- ${line##*) }; state=$1; shift 19; born=$1
  while read -r key value rest; do if [ "$key" = Uid: ]; then uid=$value; break; fi; done < /proc/$pid/status
}
until=$((SECONDS + 2)); hits=; failed=0
while [ -z "$hits" ] && [ $SECONDS -lt $until ]; do
  log=$(logcat -b events -d -v epoch -T @SINCE@ -s am_proc_start) || { failed=1; break; }
  # Starting a pipeline per poll can take longer than the decoder needs to attach.
  case "$log" in
    *',@PACKAGE@:'*':@LANE@_'*)
      count=0
      while IFS= read -r event; do
        case "$event" in
          *'[0,'*',@PACKAGE@:'*':@LANE@_'*) hits=$event; count=$((count + 1)); echo "$event" ;;
        esac
      done <<EOF
$log
EOF
      ;;
  esac
done
if [ "${count:-0}" = 1 ]; then
  rest=${hits#*\[0,}; pid=${rest%%,*}; rest=${rest#*,}; want=${rest%%,*}; tries=0; sent=1
  look
  while [ "$uid" != $want ] && [ -n "$born" ] && [ $tries -lt 50 ]; do sleep 0.01; look; tries=$((tries + 1)); done
  before="$uid $born"; prior=$state; tries=0
  if [ "$uid" = $want ] && [ -n "$born" ] && [[ "$prior" = [RSD] ]]; then
    kill -STOP $pid; sent=$?; look
    while [ $sent = 0 ] && [ "$state" != T ] && [ -n "$born" ] && [ $tries -lt 50 ]; do
      sleep 0.01; look; tries=$((tries + 1))
    done
    if [ $sent = 0 ] && [ "$uid $born" = "$before" ]; then
      setsid sh -c 'sleep @RESUME@
        expected=$1; owner=$2
        while read -r key value rest; do if [ "$key" = Uid: ]; then uid=$value; break; fi; done < /proc/$0/status
        read -r line < /proc/$0/stat || exit
        set -- ${line##*) }
        [ "$uid" = "$owner" ] && [ "$1" = T ] && [ "$expected" = "${20}" ] && kill -CONT $0' \
        $pid $born $want < /dev/null > /dev/null 2>&1 &
    fi
  fi
  echo "STOP $pid $want sent=$sent prior=$prior before=${before% *},${before#* } after=$uid,$born state=$state"
fi
[ $failed = 0 ]
"""


class Result(Exception):
    """The one outcome of a run, with the name that the RESULT line shows."""

    def __init__(self, name, text):
        """Keep the short name and the sentence that explains it."""
        super().__init__(f"{name}: {text}")
        self.name = name


class Device:
    """Asks the one connected device, or the one in ANDROID_SERIAL, and trusts only complete replies."""

    def __init__(self):
        """Start without a known clock. A busy device can pause between two readings, so each gives only a range."""
        self.owner = None
        self.boot_time = (float("-inf"), float("inf"))

    def acquire(self):
        """Atomic device-wide exclusion, even across hosts. A reboot retires an abandoned reservation."""
        owner = secrets.token_hex(16)
        code, _, since, _ = self.ask(f'mkdir "$lock" && mkdir "$lock/{owner}"')
        if code:
            raise Result("BUSY", "cannot reserve the device. Check for another run or reboot after interruption.")
        self.owner = owner
        return since

    def release(self):
        """Release only this run's reservation after its device commands have finished."""
        code, _, _, _ = self.ask(f'rmdir "$lock/{self.owner}" && rmdir "$lock"')
        if code:
            raise Result("LOCK LOST", "could not release the device reservation.")
        self.owner = None

    def ask(self, command):
        """Return exit code, output, epoch time and time zone of a device command, or end the run without a result."""
        prefix = 'read -r boot < /proc/sys/kernel/random/boot_id || exit 1\nlock=/data/local/tmp/med124-$boot\n'
        if self.owner:
            prefix += f'[ -d "$lock/{self.owner}" ] || exit 1\n'
        command = prefix + command
        ending = ('code=$?; read -r before rest < /proc/uptime; now=$(date "+%s.%N %z"); '
                  'read -r after rest < /proc/uptime; echo; echo "END $code $now $before $after"')
        try:
            reply = subprocess.run(["adb", "shell", f"{command}\n{ending}"], capture_output=True, text=True,
                                   errors="replace", stdin=subprocess.DEVNULL, timeout=60)
        except (OSError, subprocess.TimeoutExpired) as error:
            raise Result("NO ADB", f"adb gave no answer ({type(error).__name__}).") from error
        return self.checked(reply.stdout, reply.stderr)

    def checked(self, output, error=""):
        """Require the END line that only a complete reply has, and a clock that was not changed during the run."""
        body, _, ending = output.rstrip().rpartition("\n")
        parts = ending.split()
        if len(parts) != 6 or parts[0] != "END":
            raise Result("NO ADB", f"the reply of the device is cut off or missing. {error.strip()}")
        now, before, after = (float(parts[index]) for index in (2, 4, 5))
        self.boot_time = max(self.boot_time[0], now - after), min(self.boot_time[1], now - before)
        if self.boot_time[0] - self.boot_time[1] > CLOCK_SLACK_S:
            raise Result("CLOCK CHANGED", "the device's clock was set during the run, so times cannot be compared.")
        return int(parts[1]), body.rstrip("\n"), now, parts[3]


def parse_events(log):
    """Read process start, attach and kill events from `logcat -b events -v epoch`."""
    events = []
    for match in re.finditer(r"^\s*(\d+\.\d+)\s+\d+\s+\d+ \w (am_proc_start|am_proc_bound|am_kill)\s*: \[(.*)\]\s*$",
                             log, re.M):
        time, kind, values = float(match[1]), match[2], match[3].split(",")
        if kind == "am_proc_start" and len(values) >= 4:
            events.append(Event(time, kind, values[1], values[2], values[3], ""))
        elif len(values) >= (5 if kind == "am_kill" else 3):
            events.append(Event(time, kind, values[1], "", values[2], values[4] if kind == "am_kill" else ""))
    return events


def stopped_decoder(output, package, lane):
    """Return the start event of the decoder that was stopped for certain, or None while none has started."""
    starts = [event for event in parse_events(output) if of_lane(event, package, lane)]
    if not starts:
        return None
    if len(starts) > 1:
        raise Result("TWO DECODERS", f"{len(starts)} {lane} decoders started at once. None was stopped.")
    start = starts[0]
    stop = re.search(r"^STOP (\d+) (\d+) sent=(\d+) prior=(\w?) "
                     r"before=(\d*),(\d*) after=(\d*),(\d*) state=(\w?)$", output, re.M)
    if not stop or stop.group(1, 2) != (start.pid, start.uid):
        raise Result("NOT STOPPED", "the device did not say what it did with the new decoder.")
    if stop[5] != start.uid:
        found = f"a process of user ID {stop[5]}" if stop[5] else "no process"
        raise Result("GONE", f"PID {start.pid} was {found}, not the new decoder. Nothing was stopped.")
    if stop[4] not in ("R", "S", "D") or not stop[6]:
        raise Result("NOT STOPPED", f"PID {start.pid} was already stopped or its prior state was unclear.")
    if stop[3] != "0":
        raise Result("NOT STOPPED", f"the device refused to stop PID {start.pid}.")
    if stop.group(7, 8) != stop.group(5, 6):
        raise Result("GONE", f"PID {start.pid} ended or changed hands while it was being stopped.")
    if stop[9] != "T":
        raise Result("NOT STOPPED", f"PID {start.pid} got the signal, but its state is {stop[9] or 'unknown'}, not T.")
    return start


def of_lane(event, package, lane):
    """True for the start of a decoder of this lane."""
    return event.kind == "am_proc_start" and event.name.startswith(f"{package}:") and f":{lane}_" in event.name


def kill_after_stop(events, start, stopped_at, package, lane):
    """Return the start-timeout kill of this process after its confirmed stop, or None while there is no kill."""
    if start not in events:
        raise Result("LOG INCOMPLETE", "the start event is gone from the event log, so a kill could be missing too.")
    mine = [event for event in events if (event.pid, event.name) == (start.pid, start.name)]
    kill = next((event for event in mine if event.kind == "am_kill" and event.time >= start.time), None)
    others = [event for event in events if of_lane(event, package, lane) and event != start]
    if any(not kill or event.time <= kill.time for event in others):
        raise Result("TWO DECODERS", f"another {lane} decoder started before this one was killed.")
    if kill and kill.time <= stopped_at:
        raise Result("KILLED BEFORE THE STOP", f"Android killed PID {start.pid} ({kill.reason}) before it was stopped.")
    if any(event.kind == "am_proc_bound" for event in mine):
        raise Result("TOO LATE", f"PID {start.pid} had already reported to Android, so there is no start timeout.")
    if kill and kill.reason != START_TIMEOUT:
        raise Result("OTHER KILL", f"Android killed PID {start.pid} for another reason: {kill.reason}.")
    return kill


def exit_records(code, dump, zone):
    """Read every record of `dumpsys activity exit-info`. Android 11, 16 and 17 break the lines at other places."""
    if code != 0 or not dump.lstrip().startswith("ACTIVITY MANAGER PROCESS EXIT INFO") or "DUMP TIMEOUT" in dump:
        raise Result("DUMP UNREADABLE", f"exit code {code}, it begins with: {dump.strip()[:120] or 'nothing'}")
    history = r"Historical Process Exit for (?:uid|userId)=(\d+)"
    for line in dump.splitlines():
        heading = line.strip()
        if heading and (heading.startswith("Historical Process Exit") or "Historical Process Exit".startswith(heading)):
            if not re.fullmatch(history, heading):
                raise Result("DUMP UNREADABLE", "a history heading is incomplete.")
        if heading and (heading.startswith("ApplicationExitInfo") or "ApplicationExitInfo".startswith(heading)):
            if not re.fullmatch(r"ApplicationExitInfo #\d+:", heading):
                raise Result("DUMP UNREADABLE", "an exit record heading is incomplete.")
    records = []
    sections = re.split(r"(?m)^[ \t]*" + history + r"[ \t]*$", dump)
    if "ApplicationExitInfo" in sections[0]:
        raise Result("DUMP UNREADABLE", "an exit record has no history heading.")
    for filed_under, section in zip(sections[1::2], sections[2::2]):
        blocks = re.split(r"(?m)^[ \t]*ApplicationExitInfo #\d+:", section)[1:]
        if not blocks:
            raise Result("DUMP UNREADABLE", "a history section has no exit records.")
        for block in blocks:
            found = [re.search(pattern, block, re.M) for pattern in (
                r"\bpid=(\d+)", r"\brealUid=(\d+)", r"\bprocess=(\S+)", r"\breason=(\d+)",
                r"\bdescription=(.*?)(?: state=|$)", r"\btimestamp=(\S+ \S+)")]
            if not all(found):
                raise Result("DUMP UNREADABLE", "a record in it is cut off or has an unknown layout.")
            *values, stamp = [match[1] for match in found]
            time = datetime.strptime(stamp + zone, "%Y-%m-%d %H:%M:%S.%f%z").timestamp()
            records.append(Record(filed_under, *values, time))
    return records


def record_of(records, start, kill):
    """Return the records of exactly this kill, and those of the same process that say something else."""
    same = [record for record in records if (record.pid, record.uid, record.name) == (start.pid, start.uid, start.name)]
    exact = [record for record in same if (record.reason, record.text) == (INITIALIZATION_FAILURE, START_TIMEOUT)
             and abs(record.time - kill.time) <= RECORD_SLACK_S]
    return exact, [record for record in same if record not in exact]


def wait_for_stop(device, package, lane, since):
    """Wait for the next decoder of the lane, and return its start event and the time of its confirmed stop."""
    command = STOP_COMMAND.replace("@SINCE@", f"{since:.3f}").replace("@PACKAGE@", package).replace("@LANE@", lane)
    command = command.replace("@RESUME@", str(RESUME_S))
    now = since
    while now < since + START_WAIT_S:
        code, output, now, _ = device.ask(command)
        if code != 0:
            raise Result("LOG UNREADABLE", "the device could not read its event log.")
        start = stopped_decoder(output, package, lane)
        if start:
            return start, now
    raise Result("NO START", f"no {lane} decoder started in {START_WAIT_S} s.")


def wait_for_kill(device, package, lane, since, start, stopped_at):
    """Wait until Android kills the stopped decoder, and return that event."""
    now = stopped_at
    while now < stopped_at + KILL_WAIT_S:
        code, log, now, _ = device.ask(
            f"logcat -b events -d -v epoch -T {since:.3f} -s am_proc_start am_proc_bound am_kill")
        if code != 0:
            raise Result("LOG UNREADABLE", "the device could not read its event log.")
        kill = kill_after_stop(parse_events(log), start, stopped_at, package, lane)
        if kill:
            return kill
    raise Result("NO KILL", f"Android did not kill PID {start.pid} in {KILL_WAIT_S} s.")


def look_for_record(device, package, app_uid, start, kill):
    """Look again and again where Android files the record of this kill. This always ends the run with a result."""
    now, before = kill.time, None
    exact = other = ()
    while now < kill.time + LOOK_S:
        code, dump, now, zone = device.ask(f"dumpsys activity exit-info {shlex.quote(package)}")
        exact, other = record_of(exit_records(code, dump, zone), start, kill)
        for record in exact:
            if record.filed_under == app_uid:
                earlier = "it was the first look" if before is None else (
                    f"the look that ended {round((before - record.time) * 1000)} ms after it did not show the record")
                delay = round((now - record.time) * 1000)
                raise Result("SEEN", f"first seen under the app's user ID {app_uid} {delay} ms after the time in the "
                                     f"record, {earlier}.")
        before = now
    looked = f"in {round(now - kill.time)} s after the kill"
    if exact:
        raise Result("ELSEWHERE", f"never seen under the app's user ID {app_uid} {looked}. "
                                  f"Android filed the record under {exact[0].filed_under}.")
    if other:
        raise Result("DIFFERENT", f"no matching record {looked}. Android has one of this process with reason "
                                  f"{other[0].reason}, \"{other[0].text}\", under user ID {other[0].filed_under}.")
    raise Result("ABSENT", f"every dump was readable, and none had a record of this process {looked}.")


def run(device, package, lane, say=print):
    """Do one run. It always ends with a Result."""
    code, output, _, _ = device.ask(f"id -u; pm list packages -U {shlex.quote(package)}")
    app_uid = re.search(rf"^package:{re.escape(package)} uid:(\d+)", output, re.M)
    if code != 0 or not output.startswith("0\n") or not app_uid:
        raise Result("NOT READY", "this needs `adb root` and the installed package.")
    since = device.acquire()
    try:
        observe(device, package, lane, say, since, app_uid[1])
    except Result as result:
        # A disconnected shell may still be looking for a worker. Keep its reservation until reboot.
        if result.name != "NO ADB":
            device.release()
        raise


def observe(device, package, lane, say, since, app_uid):
    """Only the owner may start watching for the tap and attribute a stop to this run."""
    say(f"READY. Start the {lane} decoder in the app now.")
    start, stopped_at = wait_for_stop(device, package, lane, since)
    say(f"STOPPED PID {start.pid}, {start.name}. The device resumes it after {RESUME_S} s if it still exists.")
    kill = wait_for_kill(device, package, lane, since, start, stopped_at)
    say(f"KILLED by Android with \"{kill.reason}\", {kill.time - start.time:.1f} s after its start")
    look_for_record(device, package, app_uid, start, kill)


def main(arguments):
    """Run once and print the RESULT line, also when the run is interrupted."""
    if len(arguments) != 2 or not re.fullmatch(r"[\w.]+", arguments[0]) or arguments[1] not in LANES:
        print(f"Usage: stop_starting_decoder.py <package> <{'|'.join(LANES)}>", file=sys.stderr)
        return 2
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        run(Device(), *arguments, say=lambda line: print(line, flush=True))
    except KeyboardInterrupt:
        result = Result("INTERRUPTED", f"the device resumes a decoder that is still stopped after {RESUME_S} s.")
    except Result as ended:
        result = ended
    print(f"RESULT {result}", flush=True)
    return {"SEEN": 0, "ELSEWHERE": 3, "DIFFERENT": 3, "ABSENT": 3}.get(result.name, 1)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
