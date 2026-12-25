# ConversationDictationKeptRecordingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationKeptRecordingCoverageTest.kt)

## Invariant

A recording that could not be transcribed, whatever ended it, stays offered with Retry and Discard under foreground protection. Only Discard, a finished Retry or the end of its chat destroys it, and a new dictation in any chat never does.

## Owning primitive or boundary

`ConversationDictationControllerKeptRecordings` and `ConversationDictationControllerParkedRecordings`
