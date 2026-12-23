# CameraCaptureAppLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/CameraCaptureAppLockCoverageTest.kt)

## Invariant

Accepted captures and the staged shelf survive protected-shell lock disposal under their original owner. Captures after a live account/runtime replacement are rejected, each accepted readable capture is staged exactly once, and a full shelf explains a refused capture. `CameraCaptureActivityRecreationTest` drives the same contract through a real recreated Activity registry.

## Owning primitive or boundary

`ui/navigation/ProtectedShellSavedState.kt` and `ui/conversation/media/ConversationCameraCapture.kt`
