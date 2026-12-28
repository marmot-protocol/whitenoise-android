# DurableAutomaticAttachmentAdmissionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DurableAutomaticAttachmentAdmissionTest.kt)

## Invariant

The AppState coalescer corrects a network that changes away and back during a pending preference commit, and equivalent callbacks retain applied permission.

## Owning primitive or boundary

`state/AppState.kt` and `state/NativeAttachmentPermissions.kt`
