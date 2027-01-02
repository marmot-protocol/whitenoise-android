# ConversationDictationHalfHeardRequestCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationHalfHeardRequestCoverageTest.kt)

## Invariant

A successful result with too few words gets one more hearing in shorter pieces when
the request has at least eight seconds of measured voice, a qualifying cut, and time
for another hearing. If a cut or time is unavailable, the first successful text is
accepted. A blank request eligible for a second hearing keeps its original audio
boundaries for Retry when the second hearing cannot start. After three fully read
blanks, a whole request below the speech-peak threshold may be released while the
microphone is open if the levels stay steady on both sides of one background-level
change. That change can go up or down and can fall inside an audio measurement
frame. Ambiguous audio stays available for Retry.

A cut using the nearby background estimate keeps words from both hearings. Other cuts
can use the more complete reading. If a piece still needs words after its attempts,
the first text and unfinished audio remain available for Retry. While the microphone
is open, a live split piece with three fully read blank responses whose words cannot
be filled or held for confirmation from the first hearing follows the whole-request
silence invariant above. It may be released only when its peak is below the
speech-peak threshold and the measured level is steady on both sides of one
background-level change. Otherwise, it stays available for Retry even if its peak is
quiet. A kept piece stops recording visibly, retaining the already heard text and
remaining audio. A silent or steady single-level noise piece can already release its
audio after its first fully read blank attempt while the recording continues. A split
piece's blank reply with unread PCM still consumes an attempt and cannot release the
piece.

After capture ends, an unfilled split piece whose fully read blank attempts are
exhausted needs steady noise at one level or a detected steady background-level change
before the room-noise bound can release it. Its peak must be below 2% and at least ten
times below recognized voice. Ambiguous audio and pieces whose attempts end in unread
blanks stay available for Retry. Immediate silence and transcript alignment paths still
apply.

[Quiet split-piece coverage](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationQuietSplitPieceTest.kt)

## Owning primitive or boundary

`ConversationDictationControllerHearAgain.kt`, `ConversationDictationSpeechCoverage.kt`, `ConversationDictationAudioPieces.kt`, `ConversationDictationFailureResolution.kt`
