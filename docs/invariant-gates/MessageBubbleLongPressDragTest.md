# MessageBubbleLongPressDragTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleLongPressDragTest.kt)

## Invariant

A held long-press that drags across real message rows keeps its range while selection chrome appears, for own and speakable received rows in both directions.

Secondary click opens the action menu for the clicked message when selection is inactive.

## Owning primitive or boundary

`ui/conversation/messages/MessageBubble.kt` row gesture chain
