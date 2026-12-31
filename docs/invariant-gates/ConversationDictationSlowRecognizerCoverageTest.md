# ConversationDictationSlowRecognizerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationSlowRecognizerCoverageTest.kt)

## Invariant

`ConversationDictationSlowRecognizerCoverageTest` records two-minute and ten-minute dictations against a simulated speech service working at 0.2, 0.5, 1.0, and 1.5 times real time, along with short outages and a hanging service. Every recorded second reaches the draft exactly once and in order, or the recording stops visibly and Retry recovers all of it.

## Owning primitive or boundary

`audio/ConversationDictationControllerRecordingRetry.kt`, `audio/ConversationDictationControllerAnswerLimits.kt` and `ConversationDictationAudioChunkBuffer`
