# AttachmentCleanupRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentCleanupRetryCoverageTest.kt)

## Invariant

Removing an attachment ends only loads of that attachment. When cleanup interrupts a load for another attachment in the same account (voice note, inline video, document save, or share), that load waits for cleanup to finish, checks that its attachment was not removed, and runs once more. The removed attachment is not read again, and a second interruption ends the load with the normal failure.

## Owning primitive or boundary

`media/AttachmentBodyRetry.kt`, `media/AttachmentBodyFence.kt` and `state/AttachmentDerivativeEviction.kt`
