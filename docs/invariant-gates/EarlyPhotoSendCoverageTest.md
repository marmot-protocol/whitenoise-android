# EarlyPhotoSendCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/EarlyPhotoSendCoverageTest.kt)

## Invariant

A send accepted while its photos are still being prepared owns a private copy of each one before the composer clears. It sends them once, in the picked order, after a restart too, and a photo it cannot read holds only its own message until the person retries or skips that photo.

## Owning primitive or boundary

`holdEarlyPhotos`, `settleUnreadPicks`, `AttachmentCollectionOperation.sentEarly` and `ConversationStagedAttachments.forgetSent`
