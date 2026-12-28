# GroupTransferAdminPickerScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupTransferAdminPickerScreenshotTest.kt)

## Invariant

Group management, sole-admin leave and bulk departure refresh a held search when names and roles change, rank names before key matches, and reject a removed successor.

## Owning primitive or boundary

`showTransferAdminPicker` in `ui/group/GroupMembers.kt` and `ChatDepartureSuccessor` in `ui/chats/ChatDepartureBatchDialog.kt`
