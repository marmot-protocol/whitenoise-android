# BuiltinEmojiArtworkTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/BuiltinEmojiArtworkTest.kt)

## Invariant

Every bundled emoji keeps identical canonical display/send PNG bytes, built-in precedence, localized searchable names and notification artwork.

## Owning primitive or boundary

`state/BuiltinEmojiArtwork.kt`, `state/LocalEmojiArtwork.kt` and `ui/EmojiShortcodes.kt`
