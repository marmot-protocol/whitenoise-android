# ConversationMentionJumpReturnCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMentionJumpReturnCoverageTest.kt)

## Invariant

An unread-mention jump whose lookup loaded another window and then found nothing to show returns the reader to their row and offset; a jump that loaded nothing leaves them in place, and a drag, newer jump (including a kept-message jump) or account switch during the lookup or the return wins over it. A drag also stops a return's reload before it replaces the window.

## Owning primitive or boundary

`ConversationMentionLookup` in `ui/conversation/ConversationUnreadMentionJump.kt`, `restoreReader` and `jumpToKeptMessage` in `ui/conversation/ConversationMessageNavigator.kt` and `cancelForReaderScroll` in `ui/conversation/ConversationNavigationState.kt`
