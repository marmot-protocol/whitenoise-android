# StickersTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StickersTest.kt)

## Invariant

An uninstalled sticker pack leaves the installed list before any reread, so a failed or overlapping reread cannot keep loading its stickers automatically; a failed installed read is reported until a retry succeeds.

## Owning primitive or boundary

`StickerLibrary` in `state/Stickers.kt`
