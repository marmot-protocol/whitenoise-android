# DisplayBitmapsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/DisplayBitmapsCoverageTest.kt)

## Invariant

Immutable display-only cached and Compose-rendered bitmaps adopt `Bitmap.Config.HARDWARE` through `DisplayBitmaps` on Android while defaulting to software `ARGB_8888` under Robolectric software canvases; CPU-read, encoding, worker IPC, and notification decode paths never request `HARDWARE`; shared bitmap caches account for bytes via `DisplayBitmaps.byteCount`; and every encoder, share-card, shortcut, and notification boundary that may receive a cached bitmap safely converts hardware inputs without recycling shared sources.

## Owning primitive or boundary

`media/DisplayBitmaps.kt` and display-bitmap cache/boundary owners
