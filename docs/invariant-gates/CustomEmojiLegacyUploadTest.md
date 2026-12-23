# CustomEmojiLegacyUploadTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/CustomEmojiLegacyUploadTest.kt)

## Invariant

A custom emoji file stored before import was sanitized, carrying EXIF GPS, device tags and XMP (JPEG) or iTXt, tEXt and eXIf chunks (PNG), is read for sending and the bytes handed to the native upload contain none of it. A message and a reaction are each sent and checked, and both reach the upload through the one `sendCustomEmojiArtwork` path.

## Owning primitive or boundary

`state/LocalEmojiArtwork.kt` (`readLocalEmojiArtwork`) and `state/CustomEmojiSending.kt` (`uploadEmojiArtwork`)
