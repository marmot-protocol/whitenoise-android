# MediaViewerEntryFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaViewerEntryFrameTest.kt)

## Invariant

Media entry waits for the first submitted hardware frame; software hosts proceed at pre-draw; cancelled admission and captured late callbacks cannot revive a viewer.

## Owning primitive or boundary

`ui/conversation/media/MediaViewerEntryFrame.kt` window admission
