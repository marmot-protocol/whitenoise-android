# ConversationEntryUnreadJumpCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationEntryUnreadJumpCoverageTest.kt)

## Invariant

Unread entry installs a first unread message missing from the opening window with one exact window jump and no history pages, and never jumps while the read anchor is loaded, so a stale first unread behind that anchor still resolves to the message after it.

## Owning primitive or boundary

`loadConversationEntryUnreadMessageAvailable`
