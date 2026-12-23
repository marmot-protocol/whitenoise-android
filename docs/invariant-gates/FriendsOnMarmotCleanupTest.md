# FriendsOnMarmotCleanupTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/FriendsOnMarmotCleanupTest.kt)

## Invariant

Retiring an account owner cancels its pending native check once, rejects later results and blocks stale attempts from restarting it. A replacement waits for pending cleanup.

## Owning primitive or boundary

`ui/chats/newchat/FriendsOnMarmotDiscovery.kt` and `FriendsOnMarmotOwner.kt`
