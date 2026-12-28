# AttachmentPickerAppLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentPickerAppLockCoverageTest.kt)

## Invariant

Photo, document and contact selections (and the camera permission request) survive protected-shell lock disposal under their original account and chat, reach it exactly once, and are dropped after an account or chat change.

## Owning primitive or boundary

`ui/conversation/media/OriginGuardedResultLauncher.kt` and the `ui/conversation/ConversationScreen.kt` launchers
