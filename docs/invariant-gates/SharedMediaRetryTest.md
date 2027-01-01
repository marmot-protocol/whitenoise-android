# SharedMediaRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/SharedMediaRetryTest.kt)

## Invariant

The shared media grid covers the chat, so no chat is open to keep a download request. Tapping Retry or Download on a tile still loads the file, once per tap. Retry is hidden while the file loads, with or without a picture under it, and appears only if the load fails. GIFs stay still in the grid.

Browsing video tiles in a conversation's Shared media checks local availability and issues no download request for an uncached video even when automatic video downloads are enabled. A retained video opens on the first tap. For an uncached video, tapping Download or Retry loads it in place, and the next tap opens it.

## Owning primitive or boundary

`ui/conversation/media/MediaControls.kt` (`requestAttachmentDownload` and `retryAttachmentDownload`), `ImageLoadState.kt` (`loadForReader`), and `ui/medialibrary/SharedMediaTileGrid.kt` (`SharedMediaGridTile`)
