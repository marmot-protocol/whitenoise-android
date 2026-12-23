# AttachmentCollectionRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentCollectionRetryCoverageTest.kt)

## Invariant

Both collection Retry controls use the same failed-send path. If retained bytes are gone, only the chunk that still owns the failed token can replan, and token replacement and optimistic withdrawal share the group commit lock.

## Owning primitive or boundary

`retryCollectionChunk`, `retryFailedMediaSend` and `cancelOptimisticSendResult`
