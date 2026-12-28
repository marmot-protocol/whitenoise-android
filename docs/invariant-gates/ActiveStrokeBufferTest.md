# ActiveStrokeBufferTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/editor/ActiveStrokeBufferTest.kt)

## Invariant

A draw or erase stroke under the finger appends each move at bounded cost and holds fewer than twice the per-stroke point budget however long the gesture runs, its end is always the latest sample, a stroke that outgrew the budget still reports the stroke-point limit when committed, and the editor canvas never copies the whole stroke per move.

## Owning primitive or boundary

`media/editor/ActiveStrokeBuffer.kt` and `ui/conversation/media/editor/PhotoEditorScreen.kt` `EditorCanvas`
