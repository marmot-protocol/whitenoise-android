# FriendsOnMarmotRestartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/FriendsOnMarmotRestartTest.kt)

## Invariant

A People you follow check that was started before the process ended finishes from its saved receipt in a new process, with one refresh and the same token and start time. The ready count shown away from the page starts at the people already found and rises when the Worker finds another, without opening the page.

## Owning primitive or boundary

`ui/chats/newchat/FriendsOnMarmotWorker.kt` and `rememberReadyPeopleSource`
