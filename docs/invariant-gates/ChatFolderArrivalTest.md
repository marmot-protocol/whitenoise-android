# ChatFolderArrivalTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderArrivalTest.kt)

## Invariant

A folder slide keeps every drawn page at its position when the user reverses or picks another folder mid-slide, and a retarget in the same direction continues at the current speed instead of restarting from rest.

## Owning primitive or boundary

`ui/chats/ChatFolderArrival.kt` `ChatFolderTransitionState.retarget` and `rememberChatFolderTransitionState`
