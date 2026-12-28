# AuditUploadConsentTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AuditUploadConsentTest.kt)

## Invariant

Startup preserves the Android acknowledgement and never authorizes uploads without a current grant and a readable, enabled recorder. An explicit decline cannot become a renewal.

## Owning primitive or boundary

`state/AuditUploadConsent.kt`
