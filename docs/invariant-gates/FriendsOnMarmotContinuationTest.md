# FriendsOnMarmotContinuationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/FriendsOnMarmotContinuationTest.kt)

## Invariant

The worker uses the original request time when restoring cached counts and ready badges. A constraint interruption cancels the exact native refresh before resuming the same request, and a retired discovery accepts no resume.

## Owning primitive or boundary

`ui/chats/newchat/FriendsOnMarmotDiscovery.kt`
