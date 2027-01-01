# FileUploadProgressCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/FileUploadProgressCoverageTest.kt)

## Invariant

A pending file shows MDK's current phase and attempt. A retry or re-encryption can restart from zero. The cumulative start watchdog cannot supply the displayed byte count.

[Retained sends](../../app/src/test/java/dev/ipf/whitenoise/android/state/RetainedMediaUploadFileBackedTest.kt) cover cancellation and retry resets.
[Native control](../../app/src/test/java/dev/ipf/whitenoise/android/state/FileBackedComposerUploadTest.kt) covers reader lifetime.
[Controller retries](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationFileBackedMediaSendTest.kt) clear failed progress.
[Ring fractions](../../app/src/test/java/dev/ipf/whitenoise/android/state/FileUploadProgressTest.kt) distinguish zero from an unknown total.
[File and video bubbles](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/PendingUploadProgressScreenshotTest.kt) show the current phase and drop the previous send's bytes.

## Owning primitive or boundary

`FileBackedComposerUpload.reportTransferProgress` polls the native snapshot. `RetainedMediaUpload.reportTransferProgress` publishes it without comparing it to the previous fraction.
