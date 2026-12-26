# HeldGifRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/HeldGifRetryTest.kt)

## Invariant

When images load only after a tap, a GIF that kept its picture but lost its file shows Retry over that picture. This covers a message, an album tile, and a GIPHY card. Nothing is fetched before a tap, and one tap fetches once. One tap on an attachment allows one download, however often its transfer reports the file or another attachment is tapped. If the file is lost again, a tile that grows waits for a new tap. For a GIPHY card, one tap fetches the file even while another GIF plays. If the card's file is lost again after a reload, Retry appears on any network, and only a tap fetches the file. Retry is not shown while the app is still looking for the file on the device, while motion is off, or over a photo.

## Owning primitive or boundary

`ui/conversation/media/ImageLoadState.kt` (`animationNeedsTap`, `GifReloadEpochs`), `GiphyPixelCache.kt` (`giphyNeedsTap`) and `InlineAttachmentImage.kt` (`InlineAnimationSource.keepsStill`, `lostAgain`, `requestFile`)

## JVM regression test

`HeldGifRetryTest` forces the file to arrive before the picture is ready. With the tap guard
disabled, resizing can reuse the earlier tap and start a second download. The JVM test fails
when it counts that second download.

## End-to-end coverage of file removal and resize

[HeldGifRetryDeviceTest](../../app/src/androidTest/java/dev/ipf/whitenoise/android/ui/conversation/media/HeldGifRetryDeviceTest.kt)
covers a single attachment and an album tile with automatic downloads off. After one Retry tap,
the server holds the first response until MDK handles two explicit requests for the same GIF.
The decoder waits for the download intent to close before returning pixels.

After playback starts, each case removes the file, keeps its still, requests a larger decode
size and rotates the activity. The still and Retry must remain visible, and the server must
count one GET. Both cases also passed with the tap guard disabled on the emulator, so a device
pass alone cannot establish that the guard prevents a second download.

See [the fixture instructions](../../tools/attachment-fixture/README.md#gif-retry-after-resizing).
