# TypedComposerRemovedTargetTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/TypedComposerRemovedTargetTest.kt)

## Invariant

When a live deletion or complete refresh proves the selected message is gone, end the matching reply or edit while retaining typed text. A local send keeps its target until its own projection settles.

## Owning primitive or boundary

`state/ConversationControllerDeletion.kt`, `state/ConversationControllerProjection.kt` and `state/TimelineMessageOverlays.kt`
