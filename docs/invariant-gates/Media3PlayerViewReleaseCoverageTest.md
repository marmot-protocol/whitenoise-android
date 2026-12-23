# Media3PlayerViewReleaseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/Media3PlayerViewReleaseCoverageTest.kt)

## Invariant

Every video view detaches its player on release, and disposal clears the published handle first.

## Owning primitive or boundary

`ui/conversation/media/MediaVideo.kt`
