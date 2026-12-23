# MediaPressIndicationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaPressIndicationTest.kt)

## Invariant

Ready motion-enabled image controls keep visible bounded press, focus and hover feedback without a platform ripple; cancellation, reuse and theme updates preserve interaction ownership, and the Close button retains its disabled behavior and 48 dp target.

## Owning primitive or boundary

`ui/conversation/media/MediaPressIndication.kt` and ready-image/Close consumers
