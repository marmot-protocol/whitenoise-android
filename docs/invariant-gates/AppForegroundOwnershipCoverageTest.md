# AppForegroundOwnershipCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/AppForegroundOwnershipCoverageTest.kt)

## Invariant

The application owns foreground edges across Main and the camera. A durable transfer uses activity visibility before foreground promotion and records a live card only after admission.

## Owning primitive or boundary

`WhiteNoiseApplication`, `AppForegroundActivities` and `AttachmentDownloadWorker`
