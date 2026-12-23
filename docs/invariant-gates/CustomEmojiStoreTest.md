# CustomEmojiStoreTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/CustomEmojiStoreTest.kt)

## Invariant

An imported custom emoji is stored without EXIF GPS, device tags, XMP or PNG text chunks, an animated GIF stays animated and loses its comment, and a legacy file is cleaned when read. Built-in and installed-set artwork is not covered by these tests.

## Owning primitive or boundary

`ui/CustomEmojiStore.kt` (`sanitizedEmojiBytes`)
