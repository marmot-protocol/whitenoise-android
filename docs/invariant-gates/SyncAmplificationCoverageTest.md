# SyncAmplificationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/SyncAmplificationCoverageTest.kt)

## Invariant

The per-account unread refresh uses a Ready MDK attention total before any chat-list and roster scan. Runtime event collectors discard unwanted events on IO before resuming Main. Agent stream reads run on IO. Identical streamed group records skip the map copy, and the unread filter reads the row revision only while on.

## Owning primitive or boundary

`state/AppStateAccountUnread.kt`, `state/EventStreamFilter.kt`, `ui/devices/DeviceLinkBinding.kt`, `state/ChatsControllerProjection.kt`, `ui/chats/ChatListUnreadFilter.kt` and `ui/conversation/agent/`
