# FriendsOnMarmotDiscoveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/FriendsOnMarmotDiscoveryTest.kt)

## Invariant

Progress remains visible across rounds. The next round starts immediately when more follows need checking, and the wait starts on MDK's throttled response. Re-entering an already running or finished check preserves its state.

## Owning primitive or boundary

`ui/chats/newchat/FriendsOnMarmotDiscovery.kt` and `FriendsOnMarmotState.kt`
