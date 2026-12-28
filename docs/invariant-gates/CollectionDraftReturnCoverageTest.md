# CollectionDraftReturnCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/CollectionDraftReturnCoverageTest.kt)

## Invariant

The open composer reloads its native draft when a collection gives up an unsent original after cancellation, Skip failed, or discard. An in-flight original stays hidden until settlement, and late acceptance keeps it hidden. The refresh is scoped to the owning account and chat. The returned original can be removed from the native draft.

## Owning primitive or boundary

`state/AttachmentCollectionRegistry.kt` and `ui/conversation/ConversationDraftRestoration.kt`
