# UnreadEntryReadingStartCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/UnreadEntryReadingStartCoverageTest.kt)

## Invariant

Opening a conversation with unread messages lands the first unread message's beginning at the top of the clear reading viewport: an expanded message taller than the screen opens at its first line, a short first unread row with a screen of newer unread rows is top-aligned, and a fitting backlog rests at the natural tail. The unread line keeps the chat list's count while newer messages are not loaded, and corrects an outdated count once the newest message is.

## Owning primitive or boundary

`conversationViewportEntryPosition` in `ui/conversation/ConversationViewportRestorationOwner.kt` and `enterAtUnreadBoundary` in `ui/conversation/ConversationNotificationLanding.kt`, and `rememberConversationEntryUnreadSnapshot` in `ui/conversation/ConversationEntryUnreadSnapshot.kt`
