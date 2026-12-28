# AttachmentPlaintextCacheTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/AttachmentPlaintextCacheTest.kt)

## Invariant

A shared-file trim cannot stall playback holds or touches, and same-directory publication, holds and eviction still share the cache budget.

## Owning primitive or boundary

`media/AttachmentPlaintextCache.kt`
