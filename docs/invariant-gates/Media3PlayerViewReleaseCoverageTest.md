# Media3PlayerViewReleaseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/Media3PlayerViewReleaseCoverageTest.kt)

## Invariant

Every video view detaches its player on release, and disposal clears the published handle first. Every video
surface keeps the screen on through its own view while its player plays.

## Owning primitive or boundary

`ui/conversation/media/MediaVideo.kt` and `ScreenAwakePlayerView` in `ui/conversation/media`
