# HeldGifRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/HeldGifRetryTest.kt)

## Invariant

When images load only after a tap, a GIF that kept its picture but lost its file shows Retry over that picture. This covers a message, an album tile, and a GIPHY card. Nothing is fetched before a tap, and one tap fetches once. One tap on an attachment allows one download, however often its transfer reports the file or another attachment is tapped. If the file is lost again, a tile that grows waits for a new tap. For a GIPHY card, one tap fetches the file even while another GIF plays. If the card's file is lost again after a reload, Retry appears on any network, and only a tap fetches the file. Retry is not shown while the app is still looking for the file on the device, while motion is off, or over a photo.

## Owning primitive or boundary

`ui/conversation/media/ImageLoadState.kt` (`animationNeedsTap`, `GifReloadEpochs`), `GiphyPixelCache.kt` (`giphyNeedsTap`) and `InlineAttachmentImage.kt` (`InlineAnimationSource.keepsStill`, `lostAgain`, `requestFile`)
