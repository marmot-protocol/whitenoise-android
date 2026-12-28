# DisplayThumbnailInvalidationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DisplayThumbnailInvalidationCoverageTest.kt)

## Invariant

Every original-cache removal, expiry sweep and wipe goes through the paired helpers, deletion and maintenance paths reach derivative cleanup, and originals go before the derivative fence. That each helper retires both caches is owned by `DisplayThumbnailRetentionTest`.

## Owning primitive or boundary

`DisplayThumbnailRequest.kt` paired cleanup helpers
