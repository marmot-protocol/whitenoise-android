# TextFieldEmojiArtworkTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/TextFieldEmojiArtworkTest.kt)

## Invariant

A rendered custom emoji in an authored text field acts as one character: Backspace, soft-keyboard deletion and accessibility Copy and Cut never split its shortcode, the clipboard receives the canonical authored text, and a refused clipboard write leaves the text and selection unchanged.

## Owning primitive or boundary

`ui/common/TextFieldEmojiArtwork.kt` (`emojiInput`, `copyAuthoredSelection`)
