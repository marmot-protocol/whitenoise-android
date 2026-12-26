# SharedMediaRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/SharedMediaRetryTest.kt)

## Invariant

The shared media grid covers the chat, so no chat is open to keep a download request. Tapping Retry or Download on a tile still loads the file, once per tap. Retry is hidden while the file loads, with or without a picture under it, and appears only if the load fails. GIFs stay still in the grid.

## Owning primitive or boundary

`ui/conversation/media/MediaControls.kt` (`requestAttachmentDownload` and `retryAttachmentDownload`) and `ImageLoadState.kt` (`loadForReader`)
