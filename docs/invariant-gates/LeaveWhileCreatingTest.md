# LeaveWhileCreatingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/LeaveWhileCreatingTest.kt)

## Invariant

A chat whose creation the user left never opens by itself once it is created, and its failure is named once, only to the account that started it and only while that account stayed selected. The notice calls it failed only when the outcome is known.

## Owning primitive or boundary

`GroupCreationSession.isCurrent`, `GroupCreationSession.ownsCreation` and `deliverChatFailure`
