# RecipientConfirmationNativeDeviceTest

[Test](../../app/src/androidTest/java/dev/ipf/whitenoise/android/state/RecipientConfirmationNativeDeviceTest.kt)

## Invariant

DIC-011. Reopening a pending or refused mounted dictation before admission restores the original words. After MDK accepts the same send token, reopening leaves one timeline entry and no duplicate draft, even when the relay rejects publication.

## Owning primitive or boundary

`state/MountedComposerTextSend.kt`, the native selected draft, and MDK local send status.
