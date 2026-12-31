# ConversationDictationHalfHeardRequestCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationHalfHeardRequestCoverageTest.kt)

## Invariant

Words that a speech app leaves out of a successful result are not lost with their audio. If at least 8 seconds of voice return too few letters or no words, the audio is kept and heard again at most once in shorter pieces. The transcript with more letters stays; if a piece fails, the first text and unfinished audio remain for Retry. Silence and steady noise still count as silence at once and release their audio while the recording runs.

## Owning primitive or boundary

`ConversationDictationControllerHearAgain.kt`, `ConversationDictationSpeechCoverage.kt`, `ConversationDictationAudioPieces.kt`
