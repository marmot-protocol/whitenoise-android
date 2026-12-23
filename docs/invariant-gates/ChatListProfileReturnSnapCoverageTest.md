# ChatListProfileReturnSnapCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListProfileReturnSnapCoverageTest.kt)

## Invariant

Returning from a list- or profile-opened conversation snaps to the top when the captured head moved, including a chat promoted beneath unchanged pinned chats. Other opens cannot consume stale return heads.

## Owning primitive or boundary

Chat-list return-head state machine in `ui/chats/ChatsScreen.kt`
