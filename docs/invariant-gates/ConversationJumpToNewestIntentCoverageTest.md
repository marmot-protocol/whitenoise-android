# ConversationJumpToNewestIntentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationJumpToNewestIntentCoverageTest.kt)

## Invariant

The Jump to newest control appears only after the reader scrolls or navigates away from the newest edge, or while newer pages are unloaded; a sent message or a message arriving while the reader follows the tail never shows it, even during the frames where stable-key anchoring leaves the list off its tail. A long incoming message the app lands at its first line keeps the control hidden until the reader scrolls.

## Owning primitive or boundary

`conversationJumpToNewestVisible` in `ui/conversation/ConversationJumpToNewestButton.kt`, wired in `ui/conversation/ConversationScreen.kt`
