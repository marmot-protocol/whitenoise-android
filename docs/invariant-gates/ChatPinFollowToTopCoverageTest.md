# ChatPinFollowToTopCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatPinFollowToTopCoverageTest.kt)

## Invariant

A confirmed explicit pin from swipe, row menu or selection returns the mounted chat list once to its absolute top (first item, zero offset) with the pin visible; failed pins and unpins never move the viewport, and a consumed follow never replays.

## Owning primitive or boundary

`ui/chats/ChatPinFollowToTop.kt` and its `ChatsScreen.kt` wiring
