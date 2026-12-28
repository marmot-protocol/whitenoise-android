# ComposerSendClockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ComposerSendClockCoverageTest.kt)

## Invariant

The previous bubble follows the accepted text send’s progress even when the native list consumes composer padding a frame late, for both short and expanded sends.

## Owning primitive or boundary

`ui/conversation/ComposerSendMotionGeometry.kt`
