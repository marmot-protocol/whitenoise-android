# DiskByteCacheClearContentionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/DiskByteCacheClearContentionTest.kt)

## Invariant

A clear publishes the empty index before disk cleanup. An unrelated put fsync does not hold up a playback lease.

## Owning primitive or boundary

`media/DiskByteCache.kt`
