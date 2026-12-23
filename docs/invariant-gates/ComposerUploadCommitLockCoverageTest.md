# ComposerUploadCommitLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ComposerUploadCommitLockCoverageTest.kt)

## Invariant

No composer media upload holds the chat's group commit lock across its network transfer: in-memory, file, stored-draft and owned-copy uploads each go through one funnel that takes the lock only to check Cancel and a send MDK already owns, so text sends, reactions and Cancel never wait for an upload. Admission stays under the lock and checks Cancel again. Every file transfer runs under the start watchdog a forward uses. `ComposerUploadCommitLockTest` drives the in-memory path through the controller.

## Owning primitive or boundary

`state/ComposerUploadCommitLock.kt` `uploadOutsideCommitLock` and `boundedTransfer`, `state/ConversationControllerMedia.kt` `performMediaUpload`, `state/ConversationControllerSend.kt` composer file uploads
