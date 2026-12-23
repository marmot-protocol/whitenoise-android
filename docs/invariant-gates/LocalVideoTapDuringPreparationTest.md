# LocalVideoTapDuringPreparationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/LocalVideoTapDuringPreparationTest.kt)

## Invariant

A tap on a video whose bytes are confirmed on the phone opens it, in the chat bubble and in the album and Shared media tile, even while the tile is still copying the clip to draw its poster. The tap leaves the materialization intent unchanged, so the running copy is never restarted and the clip is copied once.

## Owning primitive or boundary

`VideoTileLoadState.tapOpensLocally` in `ui/conversation/media/MediaVideo.kt`, its callers in `MediaVideoBubble` and `ui/conversation/media/MediaVideoGridTile.kt`
