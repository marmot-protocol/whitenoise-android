# ViewerImageWorkTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ViewerImageWorkTest.kt)

## Invariant

Original-source acquisition and interruptible inspection serialize before reading bytes, including codecs that return late after cancellation.

## Owning primitive or boundary

`ui/conversation/media/ViewerImageDetail.kt`
