# ChatFolderPillsBehaviorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderPillsBehaviorTest.kt)

## Invariant

Recreating the folder strip keeps early visible selections in place and reveals distant selections at the trailing edge in either layout direction.

## Owning primitive or boundary

`ui/chats/ChatFolderPills.kt` folder strip viewport
