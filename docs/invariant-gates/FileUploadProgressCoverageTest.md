# FileUploadProgressCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/FileUploadProgressCoverageTest.kt)

## Invariant

A pending file shows MDK's current phase and attempt. A retry or re-encryption can restart from zero. The cumulative start watchdog cannot supply the displayed byte count.

## Owning primitive or boundary

`FileBackedComposerUpload.reportTransferProgress` polls the native snapshot. `RetainedMediaUpload.reportTransferProgress` publishes it without comparing it to the previous fraction.
