# ImageViewerAspectTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ImageViewerAspectTest.kt)

## Invariant

Rendered base pixels use the original source aspect, including subpixel fits and nonintegrally rounded samples, so deep detail aligns with the base.

## Owning primitive or boundary

`ui/conversation/media/ImageViewerViewport.kt`
