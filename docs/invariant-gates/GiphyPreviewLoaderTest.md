# GiphyPreviewLoaderTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/GiphyPreviewLoaderTest.kt)

## Invariant

A GIF picker tile keeps sampling the frames the decoder delivers until its recording ends, even when a garbage collection runs during the recording. `Drawable` holds its callback weakly, so the recorder must keep that callback reachable until the recording ends. Playback outside the picker is not covered by these tests.

## Owning primitive or boundary

`ui/conversation/media/GiphyPreviewLoader.kt` (`captureLoop`)
