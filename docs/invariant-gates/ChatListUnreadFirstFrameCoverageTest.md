# ChatListUnreadFirstFrameCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListUnreadFirstFrameCoverageTest.kt)

## Invariant

A ready chat list opens its unread filter, from the accessible action or after dismissal, with the complete folder-scoped result (off-window unread chats included) on the first frame, without a filter loading indicator and without waiting for the one reconciling account-wide read that opening starts. A window frame that only evicts rows past its tail keeps that result complete.

## Owning primitive or boundary

Mounted unread snapshot preparation in `ui/chats/ChatsScreen.kt`
