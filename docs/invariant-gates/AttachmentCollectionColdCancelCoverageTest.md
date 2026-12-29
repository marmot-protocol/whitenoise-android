# AttachmentCollectionColdCancelCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentCollectionColdCancelCoverageTest.kt)

## Invariant

Cancelling an attachment collection after partial acceptance records cancelRequested in the existing journal envelope so the cancel intent survives reload. Older journal records without cancel intent stay readable and retain ordinary resume behavior. When cancellation is set, a confirmed NOT_ACCEPTED result cancels the unresolved in-flight chunk, while already-cancelled files stay cancelled. Late acceptance of the in-flight chunk stays published, and previously accepted files remain published. When the in-flight token remains unresolved across reload, it keeps paused ownership, and Resume reconciles that token without restarting the collection.

Cancel becomes visible in the collection and withdraws its outgoing token only after the ordered journal records cancellation. A failed write reports a storage error and leaves Cancel retryable. Earlier queued writes cannot replace a recorded cancellation.

Both first MDK admission and direct failed-bubble Retry wait for a pending Cancel. A failed required cancellation journal write still allows the same send to proceed. Accepted draft cleanup waits for pending cancellation before recording the accepted files and caption. A terminal Cancel with no unresolved token or cleanup removes the journal entry without a rewrite. A failed unlink keeps the operation and its private sources available for another attempt.

[Android process restart test](../../app/src/androidTest/java/dev/ipf/whitenoise/android/ui/conversation/ConversationCollectionColdCancelDeviceTest.kt) and [fixture instructions](../manual-release-testing/README.md#cold-attachment-collection-cancellation-fixture)

## Owning primitive or boundary

`state/AttachmentCollectionCancellation.kt`, `state/AttachmentCollectionJournal.kt`, `ui/conversation/AttachmentCollectionLaunch.kt` and `ui/conversation/AttachmentCollectionResume.kt`
