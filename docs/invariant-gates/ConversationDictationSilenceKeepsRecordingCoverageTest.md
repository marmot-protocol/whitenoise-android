# ConversationDictationSilenceKeepsRecordingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationSilenceKeepsRecordingCoverageTest.kt)

## Invariant

A manual dictation keeps recording through silence. While the microphone stays open, White Noise can
release silence when a whole request stays below the speech peak without indications of voice and
the provider reads it in full without a word. That release keeps the retry budget and the
10-minute audio limit from ending the dictation.

For a whole live request, the three-fully-read-blank protection applies only to unsplit audio that is
eligible for a second hearing (neither anchored to earlier recognized audio nor previously split)
and is at least 12 seconds long with at least 8 seconds of measured voice. A safe place to cut may
still be unavailable. While recording, after those three fully read blanks, the request can release
only if the audio is below 2% peak and has steady noise on both sides of one background-level
change. If release cannot be justified, the recording visibly stops and retains the audio for Retry.
Other quiet whole requests can settle earlier, on the initial fully read blank or after a replay.
Audible speech and the last part of a finished dictation stay outside this open-microphone release.

## Owning primitive or boundary

`resolveFailure` in `ConversationDictationFailureResolution` and `ConversationDictationRoomNoise.kt`
