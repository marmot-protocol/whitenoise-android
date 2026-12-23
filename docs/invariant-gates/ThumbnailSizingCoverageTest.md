# ThumbnailSizingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ThumbnailSizingCoverageTest.kt)

## Invariant

Single and album image decodes follow physical layout, retain resolution-aware cache admission, and leave full-viewer resolution independent.

## Owning primitive or boundary

`ui/conversation/media/MediaImageBubbles.kt`, `ui/conversation/media/MediaViewer.kt`
