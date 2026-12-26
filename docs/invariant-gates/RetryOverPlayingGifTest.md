# RetryOverPlayingGifTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/RetryOverPlayingGifTest.kt)

## Invariant

Retry over a kept picture stands for a GIF that does not move. When its row's own load failed and the viewer then brought the file, the GIF plays in its row and Retry is gone, in a message, an album tile and a GIPHY card.

## Owning primitive or boundary

`ui/conversation/media/InlineAttachmentImage.kt` (`InlineAnimationSource.playbackStarted`), `ImageLoadState.kt` (`animationNeedsTap`) and `RemoteGiphyMediaBubble.kt`
