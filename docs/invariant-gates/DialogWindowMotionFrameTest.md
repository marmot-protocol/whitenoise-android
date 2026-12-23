# DialogWindowMotionFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/DialogWindowMotionFrameTest.kt)

## Invariant

A full-screen dialog fade writes no window attributes and does not recompose its body per frame; a dimmed dialog's window dim still follows the surface clock.

## Owning primitive or boundary

`ui/common/AnimatedAlertDialog.kt` `DialogWindowMotion` and `ui/common/IdentityImageCropDialog.kt`
