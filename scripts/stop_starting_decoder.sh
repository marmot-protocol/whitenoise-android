#!/system/bin/sh
# shellcheck shell=ksh
# Makes Android stop one decoder of the app with "start timeout", for manual case MED-124.
# Runs on an emulator after `adb root`:
#   adb shell sh -s <package> <lane> < scripts/stop_starting_decoder.sh
# Lanes: av_analysis (Transcribe), av_playback (Play), automatic_av (a new voice message arrives).
#
# Playback and transcription run in the same service, so a process search by service name can hit the wrong one. This
# script takes the process name with the lane's instance, and the PID, from the start event that Android logs after the
# script began. It stops only that process and accepts only a kill event and an exit record with the same name and PID.
package=$1
lane=$2
START_WAIT_S=60 # for the tap or the new message
KILL_WAIT_S=20  # Android's own limit is 10 seconds
LOOK_S=90       # the app looks every second for about a minute, then every 30 seconds
began=$(date +%s.%N | cut -c1-14)

# Prints the event log since the script began, only the events named in the arguments.
events() { logcat -b events -d -v epoch -T "$began" -s "$@" 2> /dev/null; }

# Prints the milliseconds since the epoch time $1.
since_ms() { date +%s.%N | awk -v from="$1" '{ printf "%d", ($1 - from) * 1000 }'; }

# Prints the UID under which Android filed the "start timeout" record of this process name and PID, or nothing. Each
# Android version breaks the lines of a record at other places, so this compares single values and not whole lines.
filed_under() {
  dumpsys activity exit-info "$package" | awk -v pid="pid=$pid" -v name="process=$name" '
    /Historical Process Exit for/ { uid = $0; sub(/.*=/, "", uid) }
    /ApplicationExitInfo #/ { same_pid = same_name = 0 }
    { for (i = 1; i <= NF; i++) { if ($i == pid) same_pid = 1; if ($i == name) same_name = 1 } }
    /description=start timeout( state=|$)/ && same_pid && same_name { print uid; exit }'
}

[ "$(id -u)" = 0 ] || { echo "Run adb root first."; exit 2; }
app_uid=$(pm list packages -U "$package" | sed -n "s/^package:$package uid:\([0-9]*\).*/\1/p")
[ -n "$lane" ] && [ -n "$app_uid" ] || { echo "Usage: <installed package> <lane>"; exit 2; }

echo "READY. Start the $lane decoder in the app now."
until=$((SECONDS + START_WAIT_S))
start=
while [ -z "$start" ]; do
  [ $SECONDS -lt $until ] || { echo "NO RESULT: no $lane decoder started in $START_WAIT_S s."; exit 1; }
  start=$(events am_proc_start | grep -F ",$package:" | grep -m 1 -F ":${lane}_")
done
fields=${start#*\[*,}
pid=${fields%%,*}
fields=${fields#*,*,}
name=${fields%%,*}
kill -STOP "$pid"
echo "STOPPED pid=$pid $name"

until=$((SECONDS + KILL_WAIT_S))
killed=
while [ -z "$killed" ] && [ $SECONDS -lt $until ]; do
  sleep 0.1
  killed=$(events am_kill | grep -m 1 -F ",$pid,$name,")
done
case $killed in
  *",start timeout,"* | *",start timeout]"*) ;;
  *) kill -CONT "$pid" 2> /dev/null; echo "NO RESULT: no start timeout of this process. ${killed:-No kill event.}"; exit 1 ;;
esac
killed_at=$(echo "$killed" | awk '{ print $1 }')
echo "KILLED by Android with start timeout"

until=$((SECONDS + LOOK_S))
uid=
while [ "$uid" != "$app_uid" ] && [ $SECONDS -lt $until ]; do
  uid=$(filed_under)
  looked=$(since_ms "$killed_at")
done
if [ "$uid" = "$app_uid" ]; then
  echo "RECORD SHOWN to the app, first seen $looked ms after the kill (uid $app_uid)"
else
  echo "RECORD NOT SHOWN to the app within $looked ms after the kill (filed under ${uid:-no uid}, the app is $app_uid)"
fi
