# AuditLogDeleteOutcomeTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AuditLogDeleteOutcomeTest.kt)

## Invariant

Clearing diagnostic logs reports success only when every listed diagnostic log and staged export was deleted without touching `audit-key-reveal.jsonl`, and diagnostic log export excludes `audit-key-reveal.jsonl` end-to-end.

## Owning primitive or boundary

`state/AppStateAuditLogs.kt` `prepareAuditLogArchiveForExport`, `deleteAuditLogs`; `state/AuditLogShare.kt` `confinedRegularAuditFile`
