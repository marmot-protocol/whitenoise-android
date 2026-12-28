# ConversationTranscriptRevealFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationTranscriptRevealFrameTest.kt)

## Invariant

Through the real conversation screen, a short cached transcript paints in the frame that measures it, and that frame matches the recomposed one. A newer row arriving after the tail commits is visible on the first frame that lays it out. A message link keeps its own clip as the transcript resizes, so rows below it still paint.

## Owning primitive or boundary

`ui/conversation/ConversationMessageList.kt` transcript reveal gate and `ConversationReverseTailVisibility.kt` live-tail pin
