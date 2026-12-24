# ViewerSaveAfterCloseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ViewerSaveAfterCloseCoverageTest.kt)

## Invariant

A Save tapped in the document viewer, the text reader, a contact card or the full-screen picture viewer finishes after that surface closes. It publishes one whole file and shows one message, and a second Save of the same document, text file or contact card is ignored while the first runs. A picture viewer that is still open shows the message itself, so the app adds none. Sign Out & Wipe stops the Save, deletes its partial entry and reports nothing. Every production caller of the picture viewer passes the app state that owns its Save.

## Owning primitive or boundary

`ui/conversation/media/AttachmentSaveLaunch.kt` `launchAttachmentSave`, called from `ui/conversation/media/TextAttachmentNativeActions.kt` and `ui/conversation/share/ReceivedContactActions.kt`; `ui/profile/AvatarViewerSave.kt` `saveViewedPicture`
