# LocalVideoTapDuringPreparationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/LocalVideoTapDuringPreparationTest.kt)

## Invariant

A tap on a video whose bytes are confirmed on the phone, in the chat bubble or in the album and Shared media tile, calls the open callback exactly once while the tile is still copying the clip to draw its poster, and never sends a download to MDK. The tile's counting resolver sees one copy before and after the tap, so the tap does not restart the tile's copy. The viewer is not composed: that it joins the tile's copy rather than starting another rests on the materialization `SingleFlight` being keyed by playback slot, which this test does not exercise.

## Owning primitive or boundary

`VideoTileLoadState.tapOpensLocally` in `ui/conversation/media/MediaVideo.kt`, its callers in `MediaVideoBubble` and `ui/conversation/media/MediaVideoGridTile.kt`
