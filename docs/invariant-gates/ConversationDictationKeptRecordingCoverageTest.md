# ConversationDictationKeptRecordingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationKeptRecordingCoverageTest.kt)

## Invariant

A recording that could not be transcribed, whatever ended it, stays offered with Retry and Discard under foreground protection. Only Discard, a finished Retry or the end of its chat or account destroys it. A new dictation in any chat and App Lock never do.

Callers outside the controller can end or change its state, so the gate holds a table of every event the controller accepts and what each does with a recording that waits, is being retried or was set aside. It finds the events by reflection in the controller class and its topic files, so a new event fails until its author adds a row.

## Owning primitive or boundary

`ConversationDictationControllerKeptRecordings` and `ConversationDictationControllerParkedRecordings`
