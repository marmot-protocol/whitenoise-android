# AttachmentCollectionColdCancelCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentCollectionColdCancelCoverageTest.kt)

## Invariant

Cancelling an attachment collection after partial acceptance records cancelRequested in the existing journal envelope so the cancel intent survives reload. Older journal records without cancel intent stay readable and retain ordinary resume behavior. When cancellation is set, a confirmed NOT_ACCEPTED result cancels the unresolved in-flight chunk, while already-cancelled files stay cancelled. Late acceptance of the in-flight chunk stays published, and previously accepted files remain published. When the in-flight token remains unresolved across reload, it keeps paused ownership, and Resume reconciles that token without restarting the collection.

Cancel becomes visible in the collection and withdraws its outgoing token after the ordered journal records cancellation. Earlier queued writes cannot replace a recorded cancellation.

First admission of a finished upload and Retry from its failed bubble wait for the pending Cancel to finish recording. When a required cancellation write fails, that same transfer may continue, the existing retry toast shows storage detail, and Cancel remains available. Accepted draft cleanup waits for pending cancellation before recording the accepted files and caption. A terminal Cancel with no unresolved token or cleanup removes the journal entry directly. A failed unlink keeps the operation and its private sources available for another attempt.

A journaled Cancel stops a collection's first prepared-media admission through the real controller and native engine boundary, as verified by `AttachmentCollectionNativeAdmissionTest.collectionCancelStopsFirstPreparedMediaAdmission`, which holds the cancel write and ensures the engine never admits the token.

[Android process restart test](../../app/src/androidTest/java/dev/ipf/whitenoise/android/ui/conversation/ConversationCollectionColdCancelDeviceTest.kt) and [fixture instructions](../manual-release-testing/README.md#cold-attachment-collection-cancellation-fixture)

## Owning primitive or boundary

`state/AttachmentCollectionCancellation.kt`, `state/AttachmentCollectionJournal.kt`, `ui/conversation/AttachmentCollectionLaunch.kt` and `ui/conversation/AttachmentCollectionResume.kt`
