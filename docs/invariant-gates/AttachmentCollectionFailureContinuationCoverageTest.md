# AttachmentCollectionFailureContinuationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentCollectionFailureContinuationCoverageTest.kt)

## Invariant

One failed file never holds the files behind it in a multi-attachment send. A failed chunk is set aside, every other chunk is still sent one upload at a time, and the send then waits with its failed chunks for Retry failed, a single Retry, Skip failed or Cancel. No file and no caption is sent twice. Until the caption is sent it goes with whichever file is sent next, so a file MDK accepted always means the caption was accepted too, and a restart has none left to send. A message the person discards is skipped in the journal before the discard returns. A lost connection makes the remaining files wait instead of failing them, and a journal record left on a failed chunk still loads and resumes.

## Owning primitive or boundary

`AttachmentCollectionOperation.nextChunk`, `CollectionSetAside`, `AttachmentCollectionSender.step` and `retryFailedCollectionChunks`
