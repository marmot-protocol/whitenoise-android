# ChatListFirstRowsInputCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListFirstRowsInputCoverageTest.kt)

## Invariant

The first chats to fill an empty Chats screen accept a tap on their first composed frame, and the tapped chat opens. A later reorder of visible chats still drops taps until its rows settle.

## Owning primitive or boundary

`rememberChatListRowPlacementGate` in `ui/chats/ChatListRowMotionDuration.kt` decides what counts as a first fill, and `rememberChatListHeadReorderGate` in `ChatListHeadReorderMotion.kt` follows it; folder, search, refill and account cases in `ChatListFirstRowsGateTest`.
