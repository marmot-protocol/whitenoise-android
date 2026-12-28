# ShapedTouchFeedbackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/ShapedTouchFeedbackCoverageTest.kt)

## Invariant

A round or rounded control draws its press highlight on its visible shape: no click modifier inside a shaped Surface's modifier or before a round clip, no clickable box around a round child or round component without a shaped highlight, and no IconButton stretched into a capsule. Only a clip in the click's own modifier chain excuses it, and `indication = null` passes only when that receiving control draws feedback for the same source binding, directly or through its named source parameter. Audited exceptions are counted.

## Owning primitive or boundary

`shapedTouchTarget`, `shapedPressFeedback` and `CenteredCircleShape` in `ui/common/ShapedTouch.kt`, and `FloatingControlDisc`
