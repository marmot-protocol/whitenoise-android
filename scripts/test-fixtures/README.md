# Captured Maestro report

`maestro-2.11.0-signin-junit.xml` is the unchanged JUnit output from the nine positive Sign In journeys in [Sign In campaign](https://github.com/marmot-protocol/whitenoise-android/actions/runs/37671117334), using checksummed Maestro CLI 2.11.0, flow revision `1363985193a0cb8395b87cc3b5080dfbdb412c7d` and retained app source `317329ea1e1df88e08fd3bbba7a0c8a11d702398`. It contains synthetic test-case metadata only. Preserve its bytes so the report parser is checked against actual CLI output. Its successful testcase nodes include `status="SUCCESS"`; absence of that expected status remains incomplete evidence for this pinned CLI.

Captured file SHA-256: `bdad9a8d6c0479c803985e37d1664498d6014c8cbec1112044cce7b4f321b9bd`.

# Android start-timeout records

`decoder-start-timeout/` holds real output from the runs for PR #6452 on 2026-12-26, for `scripts/test_stop_starting_decoder.py`. The `exit-info-android-*.txt` files are `dumpsys activity exit-info <package>` from an Android 11 and an Android 16 emulator and from a Pixel 9a with Android 17. They are shortened to two whole records each. Every kept line is unchanged, because the three versions break the lines of a record at other places. `events-android-17.txt` holds the event-log lines of the two processes in the Android 17 dump. The record of PID 13159 is filed under the decoder's own user ID, so the app never saw it. The accounts and messages were synthetic, and the files contain only process names, IDs and times.
