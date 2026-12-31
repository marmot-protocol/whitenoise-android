# ConversationDictationHalfHeardRequestCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationHalfHeardRequestCoverageTest.kt)

## Invariant

Words that a speech app leaves out of a successful result are not lost with their audio.
If at least 8 seconds of voice return too few letters or no words, the audio is kept and
heard again at most once in shorter pieces. A cut that relies on the nearby background
estimate keeps words from both hearings. For other cuts, the transcript with more
letters stays. If a piece fails, the first text and unfinished audio remain for Retry.
Silent or steady-noise pieces of a second hearing can release their audio after the
first attempt while the recording continues.

## Owning primitive or boundary

`ConversationDictationControllerHearAgain.kt`, `ConversationDictationSpeechCoverage.kt`, `ConversationDictationAudioPieces.kt`
