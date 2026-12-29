# AttachmentCollectionFailureContinuationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentCollectionFailureContinuationCoverageTest.kt)

## Invariant

One failed file never holds the files behind it in a multi-attachment send. A failed chunk is set aside, every other chunk is still sent one upload at a time, and the send then waits with its failed chunks for Retry failed, a single Retry, Skip failed or Cancel. No file and no caption is sent twice, a lost connection makes the remaining files wait instead of failing them, and a journal record left on a failed chunk still loads and resumes.

## Owning primitive or boundary

`AttachmentCollectionOperation.nextChunk`, `CollectionSetAside`, `AttachmentCollectionSender.step` and `retryFailedCollectionChunks`
