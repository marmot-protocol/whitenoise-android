# OptimisticSentPreviewWaitingRowTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/OptimisticSentPreviewWaitingRowTest.kt)

## Invariant

Mark as read targets the latest accepted message or eligible group activity. An incomplete read-target lookup leaves the read marker, manual unread and notifications intact. Unread updates from actions, subscriptions or snapshots appear while a waiting send preview remains visible. A failed send keeps its failed preview until discarded. Discarding restores the previous preview and preserves the unread changes.

## Owning primitive or boundary

`state/ChatListReadTarget.kt`, `state/ChatsControllerOptimisticPreview.kt`, `state/OptimisticChatListPreviewState.kt` `keepingLastMessageOf`
