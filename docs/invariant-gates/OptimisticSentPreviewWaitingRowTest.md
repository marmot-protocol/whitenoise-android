# OptimisticSentPreviewWaitingRowTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/OptimisticSentPreviewWaitingRowTest.kt)

## Invariant

While a sent message still waits, every other field of a newer chat row such as its unread mark shows at once from an action, a subscription update or a snapshot, and the preview keeps the waiting text. A discarded or failed send restores the previous last message without undoing those fields.

## Owning primitive or boundary

`state/ChatsControllerOptimisticPreview.kt`, `state/OptimisticChatListPreviewState.kt` `keepingLastMessageOf`
