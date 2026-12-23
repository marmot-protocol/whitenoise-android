# MediaViewerContentBoundsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaViewerContentBoundsCoverageTest.kt)

## Invariant

Unzoomed viewer images and video fit the whole frame, opaque viewer chrome never shares space with the media or its playback controls, and a video page reveals and hides that chrome with its native controller.

## Owning primitive or boundary

`MediaViewerFrame` slot layout and `viewerPlayerView` in `ui/conversation/media`
