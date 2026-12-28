# BuiltinEmojiArtworkRegionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/BuiltinEmojiArtworkRegionTest.kt)

## Invariant

Every bundled emoji crop is the tight square around its artwork, so built-ins draw at the same size as Unicode and uploaded emoji.

## Owning primitive or boundary

`ui/EmojiShortcodes.kt` (`builtinArtworkRegion`)
