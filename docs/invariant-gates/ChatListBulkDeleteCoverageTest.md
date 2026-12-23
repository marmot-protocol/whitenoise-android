# ChatListBulkDeleteCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListBulkDeleteCoverageTest.kt)

## Invariant

Bulk local delete wipes device data only and never leaves the group.

## Owning primitive or boundary

`ui/chats/ChatsScreen.kt` and the local-wipe path in `state/ChatsController.kt`
