# AttachmentStorageFullTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentStorageFullTest.kt)

## Invariant

When MDK refuses to copy a downloaded attachment for another app because the disk is full, every entry point that asked for the copy (opening a file, installing an APK, viewing a contact card) ends at once and shows `error_storage_full`. It does not report the attachment as missing or unreadable, does not download it again, and does not leave the tap pending. The rule follows the typed `MarmotKitException.StorageFull`, never message text or a free-space check in the app. `SharedPhotoShareTest` covers the same rule for shared photos, which also stay selected.

## Owning primitive or boundary

`ui/conversation/media/MediaFileAccess.kt`, `ui/conversation/media/AttachmentHandoffAcquisition.kt` and the callers that turn its result into a message
