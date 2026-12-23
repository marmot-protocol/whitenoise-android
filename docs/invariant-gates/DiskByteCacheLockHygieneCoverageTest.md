# DiskByteCacheLockHygieneCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/DiskByteCacheLockHygieneCoverageTest.kt)

## Invariant

`DiskByteCache` guards only pure in-memory index state with `synchronized(this)`, keeping temp-file creation, rename, directory fsync, and stale/poisoned unlinks on `publicationLock` and clear scans on the separate directory write fence, and file reads outside the index monitor, so main-thread `contains()` never stalls while expiry, wipe fencing, bounded `getIfSmall()` reads and same-key replacement generation consistency for `get()` and `materialize()` remain intact.

## Owning primitive or boundary

`media/DiskByteCache.kt` `publicationLock` and index monitor
