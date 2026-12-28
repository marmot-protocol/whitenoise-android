# AuditLogExportRecreationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/AuditLogExportRecreationTest.kt)

## Invariant

An audit-log export reports to whichever Diagnostics screen is showing when its job ends: an Activity recreation during staging still opens the destination picker, one during the document write still frees Choose files, Export and Delete, one behind the document picker still writes the picked document, leaving the screen with the picker open frees those rows, and a process restart never restores an export with no job behind it.

## Owning primitive or boundary

`ui/settings/AuditLogExportState.kt` `auditLogExport` and `ui/settings/DiagnosticsImprovementsScreen.kt` `AuditLogExportFlow`
