# AttachmentTransferCoordinatorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentTransferCoordinatorTest.kt)

## Invariant

A cancelled attachment transfer stops owning its attachment at once, even while it is still unwinding. A retry or tap never joins or promotes it, and its late result cannot overwrite a retry failure or a verified local body.

## Owning primitive or boundary

`state/AttachmentTransferCoordinator.kt` `request`, `markTapped` and `cancel`
