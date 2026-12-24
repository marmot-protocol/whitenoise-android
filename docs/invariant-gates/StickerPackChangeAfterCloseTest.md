# StickerPackChangeAfterCloseTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/stickers/StickerPackChangeAfterCloseTest.kt)

## Invariant

Adding or removing a sticker pack finishes, or reports its failure, after its page or sheet closes. A pack page opened during that change shows its progress and can't start a second one.

## Owning primitive or boundary

`StickerPackToggle` in `ui/conversation/stickers/StickerPackPages.kt`, launched through `WhiteNoiseAppState.launchMutation`, and `StickerPackChanges.changeOnce` in `state/Stickers.kt`
