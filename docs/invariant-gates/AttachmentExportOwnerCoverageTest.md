# AttachmentExportOwnerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentExportOwnerCoverageTest.kt)

## Invariant

Every explicit attachment export to MediaStore passes an owner check that runs after its bytes are written and before the pending entry is published, and no caller passes an empty check. Retiring the conversation's account (Sign Out & Wipe or removing the account) while message Save writes deletes the pending entry, keeps saves that already completed and cancels the rest; another active account or a refresh that still lists the account does not stop the save. Every caller runs its Save through `trackAttachmentSave`, and Sign Out & Wipe holds the account's Saves for its whole run: it cancels a Save still writing, waits until its pending entry is deleted, and starts no new Save until it reports. A Save started from the Files tab or the media viewer runs through `launchAttachmentSave` in the app's scope, so closing its row, library or viewer does not cancel it, and a second Save of the same attachment is ignored while it runs. Document external-open materialization forwards `reference.ciphertextSha256` into `AttachmentCachePublication.capturePermit` so retention sweeps abort in-flight writes by ciphertext hash.

## Owning primitive or boundary

`ui/conversation/media/AttachmentExportOwner.kt` `attachmentExportOwnerCheck` and `trackAttachmentSave`, `ui/conversation/media/AttachmentSaveLaunch.kt` `launchAttachmentSave`, `ui/conversation/media/AttachmentExternalOpen.kt` `materializeDocumentAttachmentSource`, `state/AttachmentSaveSettlement.kt`, `state/AppState.kt` `signOutAndWipeActiveAccountLocked`, `MediaStoreSave.kt` and `AttachmentPlatformLaunchers.kt` `saveDocumentWithFallback`
