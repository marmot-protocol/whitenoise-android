# EarlyPhotoSendCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/EarlyPhotoSendCoverageTest.kt)

## Invariant

A send accepted while its photos are still being prepared owns a private copy of each one before the composer clears. It sends them once, in the picked order, after a restart too, even when a restored or reopened composer still held them, and a photo it cannot read holds only its own message until the person retries or skips that photo. A photo that no longer fits its message once prepared moves to the next one instead of being refused.

## Owning primitive or boundary

`holdEarlyPhotos`, `settleUnreadPicks`, `withOverflowMoved`, `dropEarlySendRows`, `collectionOwnedDraftIds`, `AttachmentCollectionOperation.sentEarly` and `ConversationStagedAttachments.forgetSent`
