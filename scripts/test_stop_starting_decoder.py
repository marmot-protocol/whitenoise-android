"""Checks that the MED-128 script names every way a run can go wrong, and never reports one of them as a success."""
from contextlib import redirect_stdout
import io
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest import mock

from scripts import stop_starting_decoder as tool

FIXTURES = Path(__file__).resolve().parent / "test-fixtures" / "decoder-start-timeout"
PACKAGE = "dev.ipf.whitenoise.android.dev.pr6452"
LANE = "automatic_av"
APP_UID = "10357"
ZONE = "+0100"
EVENTS = (FIXTURES / "events-android-17.txt").read_text()
SEEN_KILL, HIDDEN_KILL = "12857", "13159"  # two real kills on Android 17, the second record was hidden from the app


def dump_of(version):
    """A shortened real `dumpsys activity exit-info` of this Android version."""
    return (FIXTURES / f"exit-info-android-{version}.txt").read_text()


def lines_of(pid, kinds="am_"):
    """The real event-log lines of one process."""
    return [line for line in EVENTS.splitlines() if f",{pid}," in line and kinds in line]


class FakeDevice(tool.Device):
    """Answers the questions of one run in turn, the last answer again and again, with a clock that goes on."""

    def __init__(self, pid=SEEN_KILL, **answers):
        """Prepare a run in which `pid` is stopped 0.2 s after its start. `answers` replaces single replies."""
        super().__init__()
        self.busy = False
        self.start, self.kill = tool.parse_events("\n".join(lines_of(pid)))
        self.now = self.start.time - 1
        uid = self.start.uid
        self.answers = {
            "ready": (0, f"0\npackage:{PACKAGE} uid:{APP_UID}"),
            "stop": (0, f"{lines_of(pid, 'am_proc_start')[0]}\n"
                        f"STOP {pid} {uid} sent=0 prior=S before={uid},900 after={uid},900 state=T"),
            "kill": (0, "\n".join(lines_of(pid))),
            "record": (0, dump_of(17)),
            **answers,
        }
        self.jump = {"stop": self.start.time + 0.2, "kill": self.kill.time + 0.05}

    def ask(self, command):
        """Answer like the real device. An exception as answer stands for lost adb or an interrupted script."""
        if "mkdir " in command:
            if self.busy:
                return 1, "", self.now, ZONE
            self.busy = True
            return 0, "", self.now, ZONE
        if "rmdir " in command:
            self.busy = False
            return 0, "", self.now, ZONE
        step = ("record" if "exit-info" in command else "stop" if "kill -STOP" in command
                else "kill" if "am_kill" in command else "ready")
        self.now = max(self.now + 1, self.jump.get(step, 0)) if step != "record" else self.now + 0.1
        answer = self.answers[step]
        if isinstance(answer, BaseException):
            raise answer
        return (*answer, self.now, ZONE)


def outcome(device):
    """Run the command line against this device, and return the exit code and the name in the RESULT line."""
    printed = io.StringIO()
    with mock.patch.object(tool, "Device", lambda: device), redirect_stdout(printed):
        code = tool.main([PACKAGE, LANE])
    results = re.findall(r"^RESULT ([A-Z ]+): .+", printed.getvalue(), re.M)
    assert len(results) == 1, printed.getvalue()
    return code, results[0]


class RunTest(unittest.TestCase):
    """Runs the whole script against real log lines and dumps, with one thing changed per case."""

    def failed_stop(self, stop_line, pid=SEEN_KILL):
        """The outcome when the device reports this about the stop."""
        return outcome(FakeDevice(stop=(0, f"{lines_of(pid, 'am_proc_start')[0]}\n{stop_line}")))

    def changed_log(self, change):
        """The outcome when the event log after the stop is changed like this."""
        return outcome(FakeDevice(kill=(0, change("\n".join(lines_of(SEEN_KILL))))))

    def test_a_matching_record_under_the_app_uid_is_the_only_success(self):
        """The real visible kill succeeds."""
        self.assertEqual((0, "SEEN"), outcome(FakeDevice()))

    def test_a_record_under_the_decoder_uid_is_not_a_success(self):
        """The real hidden kill is a valid run, and the script says that the record is elsewhere."""
        self.assertEqual((3, "ELSEWHERE"), outcome(FakeDevice(HIDDEN_KILL)))

    def test_no_record_and_an_unreadable_dump_have_different_names(self):
        """An empty, refused, timed-out, failed or cut-off dump never counts as a missing record."""
        whole = dump_of(17)
        header = "".join(whole.splitlines(keepends=True)[:3])
        self.assertEqual((3, "ABSENT"), outcome(FakeDevice(record=(0, header))))
        for name, reply in {
            "empty": (0, ""),
            "refused": (0, "Permission Denial: can't dump ActivityManager from from pid=1, uid=10357 without permission"),
            "failed": (20, whole),
            "timed out": (0, header + "\n*** SERVICE 'activity' DUMP TIMEOUT (10000ms) EXPIRED ***"),
            "history without records": (0, whole.split("ApplicationExitInfo #0:", 1)[0].rstrip()),
            "empty second history": (0, whole.rsplit("ApplicationExitInfo #0:", 1)[0].rstrip()),
            "record without history": (0, whole.replace("Historical Process Exit for uid=10357", "")),
            "partial history heading": (0, header + "    Historical Process Exit for uid"),
            "heading without colon": (0, whole[:whole.index("ApplicationExitInfo #0:")] + "ApplicationExitInfo #0"),
            "second heading": (0, whole[:whole.rindex("ApplicationExitInfo #0:")] + "ApplicationExitInfo #"),
            "partial heading": (0, header + "    Historical Process Exit for uid=10357\n        ApplicationExit"),
            "cut off": (0, whole[:whole.index("description=")]),
        }.items():
            with self.subTest(name):
                self.assertEqual((1, "DUMP UNREADABLE"), outcome(FakeDevice(record=reply)))

    def test_a_record_with_another_reason_is_not_the_kill(self):
        """A record of the same process that does not say start timeout is reported as different."""
        changed = dump_of(17).replace("description=start timeout", "description=null")
        self.assertEqual((3, "DIFFERENT"), outcome(FakeDevice(record=(0, changed))))

    def test_a_record_from_another_time_or_process_is_not_the_kill(self):
        """Neither an older record with the same PID nor one of another user ID or instance matches."""
        whole = dump_of(17)
        self.assertEqual((3, "DIFFERENT"), outcome(FakeDevice(record=(0, whole.replace("17:50:49", "16:50:49")))))
        for old, new in (("realUid=99285", "realUid=99200"), ("8c558050_12", "8c558050_11")):
            with self.subTest(new):
                self.assertEqual((3, "ABSENT"), outcome(FakeDevice(record=(0, whole.replace(old, new)))))

    def test_a_process_that_is_gone_or_replaced_is_not_stopped(self):
        """The PID must belong to the new decoder before and after the stop."""
        for line in ("STOP 12857 99285 sent=1 prior=S before=, after=, state=",
                     "STOP 12857 99285 sent=1 prior=S before=10111,950 after=10111,950 state=S",
                     "STOP 12857 99285 sent=0 prior=S before=99285,900 after=, state=",
                     "STOP 12857 99285 sent=0 prior=S before=99285,900 after=99285,950 state=T"):
            with self.subTest(line):
                self.assertEqual((1, "GONE"), self.failed_stop(line))

    def test_a_refused_or_unconfirmed_stop_ends_the_run(self):
        """A failed signal, also when something else had stopped the process, one that keeps running, and no answer."""
        for line in ("STOP 12857 99285 sent=1 prior=S before=99285,900 after=99285,900 state=T",
                     "STOP 12857 99285 sent=1 prior=S before=99285,900 after=99285,900 state=S",
                     "STOP 12857 99285 sent=0 prior=S before=99285,900 after=99285,900 state=S", ""):
            with self.subTest(line):
                self.assertEqual((1, "NOT STOPPED"), self.failed_stop(line))

    def test_a_stop_requires_a_known_running_state_before_the_signal(self):
        """Even a successful signal cannot prove who stopped an already suspended worker."""
        for state in ("T", "t", "", "Z"):
            line = f"STOP 12857 99285 sent=0 prior={state} before=99285,900 after=99285,900 state=T"
            with self.subTest(state):
                self.assertEqual((1, "NOT STOPPED"), self.failed_stop(line))

    def test_a_busy_device_never_reaches_ready(self):
        """Another run owns every lane until its observation ends."""
        device = FakeDevice()
        device.busy = True
        self.assertEqual((1, "BUSY"), outcome(device))
        self.assertTrue(device.busy)

    def test_interruption_keeps_the_device_reserved(self):
        """The device shell can still send STOP after the host is interrupted."""
        device = FakeDevice(stop=KeyboardInterrupt())
        self.assertEqual((1, "INTERRUPTED"), outcome(device))
        self.assertEqual((1, "BUSY"), outcome(device))

    def test_a_completed_run_releases_the_device(self):
        """The next run can acquire the same device without resetting it."""
        device = FakeDevice()
        self.assertEqual((0, "SEEN"), outcome(device))
        self.assertFalse(device.busy)

    def test_a_kill_before_the_confirmed_stop_does_not_count(self):
        """A start timeout that came before the stop is not the one that this run caused."""
        early = self.changed_log(lambda log: log.replace("849.247", "838.900"))
        self.assertEqual((1, "KILLED BEFORE THE STOP"), early)

    def test_other_kills_do_not_count(self):
        """A kill for another reason, no kill at all, and a decoder that had already attached end the run."""
        bound = " 1798303838.800  1461  1602 I am_proc_bound: [0,12857,"
        name = tool.parse_events(EVENTS)[0].name
        self.assertEqual((1, "OTHER KILL"), self.changed_log(lambda log: log.replace("start timeout", "crash")))
        self.assertEqual((1, "NO KILL"), self.changed_log(lambda log: log.splitlines()[0]))
        self.assertEqual((1, "TOO LATE"), self.changed_log(lambda log: f"{log}\n{bound}{name}]"))

    def test_an_event_log_that_lost_entries_ends_the_run(self):
        """Without the start event the log has rolled over, so its silence proves nothing."""
        self.assertEqual((1, "LOG INCOMPLETE"), self.changed_log(lambda log: log.splitlines()[1]))
        self.assertEqual((1, "LOG INCOMPLETE"), self.changed_log(lambda log: ""))
        self.assertEqual((1, "LOG UNREADABLE"), outcome(FakeDevice(kill=(1, ""))))
        self.assertEqual((1, "LOG UNREADABLE"), outcome(FakeDevice(stop=(1, ""))))

    def test_two_decoders_of_one_lane_end_the_run(self):
        """Two starts in the first look, or a second one before the kill, are never sorted out by guessing."""
        both = "\n".join(lines_of(SEEN_KILL, "am_proc_start") + lines_of(HIDDEN_KILL, "am_proc_start"))
        self.assertEqual((1, "TWO DECODERS"), outcome(FakeDevice(stop=(0, both))))
        second = lines_of(HIDDEN_KILL, "am_proc_start")[0].replace("868.889", "840.000")
        self.assertEqual((1, "TWO DECODERS"), self.changed_log(lambda log: f"{log}\n{second}"))

    def test_no_start_lost_adb_and_an_interrupted_run_have_their_own_result(self):
        """None of them is mistaken for a finished run."""
        self.assertEqual((1, "NO START"), outcome(FakeDevice(stop=(0, ""))))
        self.assertEqual((1, "NOT READY"), outcome(FakeDevice(ready=(0, f"2000\npackage:{PACKAGE} uid:{APP_UID}"))))
        self.assertEqual((1, "NOT READY"), outcome(FakeDevice(ready=(0, "0\n"))))
        for step in ("ready", "stop", "kill", "record"):
            with self.subTest(step):
                self.assertEqual((1, "NO ADB"), outcome(FakeDevice(**{step: tool.Result("NO ADB", "gone")})))
                self.assertEqual((1, "INTERRUPTED"), outcome(FakeDevice(**{step: KeyboardInterrupt()})))


class ParsingTest(unittest.TestCase):
    """Reads the real layouts, and only starts of the wanted lane."""

    def test_every_real_layout_gives_the_same_fields(self):
        """Android 11, 16 and 17 break the lines of a record at other places."""
        for version, pid, uid, filed_under in (("11", "23913", "99003", "10166"), ("16", "10395", "99002", "10213"),
                                               ("17", "13159", "99286", "99286")):
            with self.subTest(version):
                records = tool.exit_records(0, dump_of(version), ZONE)
                self.assertEqual(2, len(records))
                record = next(record for record in records if record.pid == pid)
                self.assertEqual((filed_under, uid, "7", "start timeout"),
                                 (record.filed_under, record.uid, record.reason, record.text))

    def test_the_record_time_uses_the_zone_of_the_device(self):
        """The record's local time and the epoch time of the kill event belong to the same kill."""
        kill = tool.parse_events("\n".join(lines_of(HIDDEN_KILL)))[1]
        record = next(record for record in tool.exit_records(0, dump_of(17), ZONE) if record.pid == HIDDEN_KILL)
        self.assertAlmostEqual(kill.time, record.time, delta=0.5)

    def test_decoders_of_another_lane_or_package_are_ignored(self):
        """Playback and transcription share a service, so only the lane in the name counts."""
        output = "\n".join(lines_of(SEEN_KILL, "am_proc_start"))
        self.assertIsNone(tool.stopped_decoder(output, PACKAGE, "av_playback"))
        self.assertIsNone(tool.stopped_decoder(output, "dev.ipf.whitenoise.android", LANE))


class ReservationTest(unittest.TestCase):
    """Exercise the actual directory operations without adb or a running decoder."""

    def test_only_the_owner_can_proceed_until_release_or_a_new_boot(self):
        """A stale owner cannot run a command or release another run's reservation."""
        shell = subprocess.run
        boot = "first"

        def local_shell(args, **kwargs):
            """Substitute the device filesystem and clock, leaving the reservation checks intact."""
            command = args[-1].split("code=$?", 1)[0]
            command = command.replace("read -r boot < /proc/sys/kernel/random/boot_id", f"boot={boot}")
            command = command.replace("/data/local/tmp", '"$MED_DIR"')
            return shell(["sh", "-c", command + 'echo "END $? 1000.0 +0000 10.0 10.0"'],
                         env={"MED_DIR": directory}, **kwargs)

        with tempfile.TemporaryDirectory() as directory, mock.patch.object(subprocess, "run", local_shell):
            first, second = tool.Device(), tool.Device()
            first.acquire()
            with self.assertRaisesRegex(tool.Result, "BUSY"):
                second.acquire()
            first.release()
            second.acquire()
            # Simulate host loss without cleanup. Only a new device boot retires the stale lock.
            replacement = tool.Device()
            with self.assertRaisesRegex(tool.Result, "BUSY"):
                replacement.acquire()
            boot = "next"
            replacement.acquire()
            with self.assertRaisesRegex(tool.Result, "NO ADB"):
                second.release()
            self.assertEqual(0, replacement.ask("true")[0])
            replacement.release()


class ReplyTest(unittest.TestCase):
    """Accepts a reply only when it is complete and the clock is the same."""

    def test_a_reply_without_its_last_line_is_lost_adb(self):
        """A missing, partial or failed reply is never read as an empty answer."""
        for output in ("", "0\npackage:x", "body\nEND 0 1798303838.7", "END"):
            with self.subTest(output), self.assertRaisesRegex(tool.Result, "NO ADB"):
                tool.Device().checked(output)
        with mock.patch.object(subprocess, "run", side_effect=FileNotFoundError):
            with self.assertRaisesRegex(tool.Result, "NO ADB"):
                tool.Device().ask("true")

    def test_a_complete_reply_keeps_code_and_text(self):
        """The body, the exit code, the time and the zone arrive unchanged."""
        reply = "one\ntwo\n\nEND 3 1798303838.700 +0100 500.25 500.26\n"
        self.assertEqual((3, "one\ntwo", 1798303838.7, "+0100"), tool.Device().checked(reply))

    def test_a_clock_that_was_set_ends_the_run(self):
        """Times before and after a clock change cannot be compared. A pause of a busy device is no clock change."""
        for clock in ("1030.0", "1000.0"):
            device = tool.Device()
            device.checked("\nEND 0 1000.0 +0100 500.0 500.1\n")
            device.checked("\nEND 0 1010.1 +0100 510.0 514.0\n")
            with self.subTest(clock), self.assertRaisesRegex(tool.Result, "CLOCK CHANGED"):
                device.checked(f"\nEND 0 {clock} +0100 520.0 520.1\n")


if __name__ == "__main__":
    unittest.main()
