# TopNoticePlacementCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/TopNoticePlacementCoverageTest.kt)

## Invariant

Temporary banners render only in the one owning top slot below a screen's bars, including under every plain material scaffold's top bar, gated by app lock, timed out at the root and scoped to their conversation, and no bottom banner host or bottom inset compensation remains. Compact notices report zero height by default below actionable feedback and persistent notices while preserving status-bar and horizontal safe-drawing inset contracts. A blocked dictation pill in a short Conversation reserves its painted height above the transcript.

## Owning primitive or boundary

`ui/common/TopNotice.kt`, `ui/common/ConfirmationBubble.kt`, `ui/chats/ChatsScreen.kt`, and `ui/conversation/ConversationTransientNotice.kt`
