# ConversationDictationJumpClearanceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationDictationJumpClearanceCoverageTest.kt)

## Invariant

The conversation's Resume read-aloud, mention and Jump to newest controls end 8 dp (`FloatingControlGap`) above a floating dictation capsule they share a column with and receive their own taps; capsule size changes re-lift them, while an absent or inline capsule leaves them at rest.

## Owning primitive or boundary

`ui/conversation/ConversationNavigationStack.kt` and the capsule placement in `ui/navigation/FloatingDictationAnchor.kt`
