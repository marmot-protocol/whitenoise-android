# NativePageMotionRenderingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/NativePageMotionRenderingTest.kt)

## Invariant

Measured conversation, profile replacement and fullscreen dialog transitions keep headers opaque at native coordinates and body glyphs at their native size and position.

## Owning primitive or boundary

`ui/common/MeasuredPageMotion.kt`, `ui/navigation/RouteTransitionSurfaces.kt`, `ui/navigation/ProfileGroupOpeningPage.kt` and `ui/conversation/MeasuredPlaybackDialog.kt`
