# PausedDownloadSlotRegressionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PausedDownloadSlotRegressionTest.kt)

## Invariant

A download MDK holds without network work, paused or waiting out its retry backoff, gives its gate slot to the next download and queues for one again only if it still has work, so idle transfers never starve the four slots; taps on it still reach MDK. `NativeAttachmentFeedTest` owns the matching rule that a demand MDK leaves not requested fails at once and frees its slot.

## Owning primitive or boundary

`state/NativeAttachmentTransfers.kt` `observeNativeAttachment` and `withDownloadSlotReleased` in `state/AttachmentDownloadGate.kt`
