# CollectionDraftReturnCoverageTest

[Return coverage](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/CollectionDraftReturnCoverageTest.kt) and [journal failure coverage](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/CollectionDraftDurableReleaseTest.kt)

## Invariant

The open composer reloads its native draft when a collection gives up an unsent original after cancellation, Skip failed, or discard. An in-flight original stays hidden until settlement, and late acceptance keeps it hidden. Unsent originals stay hidden in an open or reopened composer until the collection release is recorded. A successful retry refreshes the owning account and chat so the returned original can be removed from the native draft.

## Owning primitive or boundary

`state/AttachmentCollectionRegistry.kt` and `ui/conversation/ConversationDraftRestoration.kt`
