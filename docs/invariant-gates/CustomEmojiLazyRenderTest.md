# CustomEmojiLazyRenderTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/CustomEmojiLazyRenderTest.kt)

## Invariant

A saved custom emoji is decoded only when it is drawn. A first inspection that gets no answer keeps it listed, since the directory is read once per process. A decode that gives nothing leaves the emoji listed in Settings. Everywhere else its shortcode counts as absent, so the message's or an installed set's artwork shows, or the readable `:code:`. Every copy on screen loses the emoji at once. The emoji gets one more try after the decoder's 60-second refusal and the next after a memory trim, never in a loop.

## Owning primitive or boundary

`ui/CustomEmojiStore.kt` (`CustomEmojiSet.undrawable`, `scanEntries`, `decodeAndCache`, `retryFailedDecodes`, `trimMemory`)
