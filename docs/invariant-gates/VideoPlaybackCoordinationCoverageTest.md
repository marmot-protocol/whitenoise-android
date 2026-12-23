# VideoPlaybackCoordinationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/VideoPlaybackCoordinationCoverageTest.kt)

## Invariant

Every video player owns audio focus, pauses on lifecycle STOP and noisy audio routes, never auto-resumes on foreground return, and prepares only while current with foreground-only autoplay.

## Owning primitive or boundary

`ui/conversation/media/MediaVideo.kt`
