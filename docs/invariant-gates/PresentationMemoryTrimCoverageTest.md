# PresentationMemoryTrimCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/PresentationMemoryTrimCoverageTest.kt)

## Invariant

Android trim reaches each expendable image-cache tier and retires idle isolated media workers (clean spares, idle domain workers, parked playback streams) without cold native bootstrap, account/decoder reset, active-owner cancellation, in-flight request loss or durable-media eviction; a UI-hidden trim stops spare warming.

## Owning primitive or boundary

`WhiteNoiseApplication.onTrimMemory`, presentation-cache trim boundaries and `media/sandbox/MediaWorkerResidency.kt`
