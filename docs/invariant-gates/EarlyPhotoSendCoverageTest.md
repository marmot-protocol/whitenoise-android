# EarlyPhotoSendCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/EarlyPhotoSendCoverageTest.kt)

## Invariant

A send accepted while its photos are still being prepared owns a private copy of each one copied before the composer clears. It sends them once, in the picked order, after a restart too, even when a restored or reopened composer still held them, and a photo it cannot read holds only its own message until the person retries or skips that photo. A photo that no longer fits its message once prepared moves to the next one instead of being refused. The copy step that holds Send has one shared limit for all picked photos and copies them one at a time. One photo may use at most a third of that limit while other photos wait behind it. That way, one slow cloud photo picked first does not keep photos stored on the phone from being copied. Three slow photos ahead of a phone photo can still use up the whole limit. Any photo not copied in time keeps its picker address instead of a private copy. After the app is stopped, that photo may be lost from the send if the picker's permission has ended. It is read again after acceptance with the composer's first-byte limit. Cancelling, pausing or discarding the send interrupts that read, and so does switching accounts. An account switch does not discard the send. It stays paused for its own account and can be resumed there. A provider that never answers still ends in a visible failure.

## Owning primitive or boundary

`holdEarlyPhotos`, `SharedReadDeadline`, `ChunkItemReads`, `settleUnreadPicks`, `withOverflowMoved`, `dropEarlySendRows`, `collectionOwnedDraftIds`, `AttachmentCollectionOperation.sentEarly` and `ConversationStagedAttachments.forgetSent`
