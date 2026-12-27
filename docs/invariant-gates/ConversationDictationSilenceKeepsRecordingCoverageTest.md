# ConversationDictationSilenceKeepsRecordingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationSilenceKeepsRecordingCoverageTest.kt)

## Invariant

A manual dictation keeps recording through silence. While the microphone is open, audio that stays below speech level and that the provider finished without a word is released, so neither the retry budget nor the 90-second audio limit ends the dictation. Audible speech and the last part of a finished dictation are never released that way.

## Owning primitive or boundary

`resolveFailure` in `ConversationDictationFailureResolution`
