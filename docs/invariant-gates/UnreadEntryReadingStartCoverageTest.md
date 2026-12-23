# UnreadEntryReadingStartCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/UnreadEntryReadingStartCoverageTest.kt)

## Invariant

Opening a conversation with unread messages lands the first unread message's beginning at the top of the clear reading viewport: an expanded message taller than the screen opens at its first line, a short first unread row with a screen of newer unread rows is top-aligned, and a fitting backlog rests at the natural tail.

## Owning primitive or boundary

`conversationViewportEntryPosition` in `ui/conversation/ConversationViewportRestorationOwner.kt` and `enterAtUnreadBoundary` in `ui/conversation/ConversationNotificationLanding.kt`
