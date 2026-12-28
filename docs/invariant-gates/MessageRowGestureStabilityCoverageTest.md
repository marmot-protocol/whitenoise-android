# MessageRowGestureStabilityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageRowGestureStabilityCoverageTest.kt)

## Invariant

Message-row gesture modifiers always mount their pointer nodes and gate availability per gesture, so selection chrome cannot restructure the chain and cancel an active hold.

## Owning primitive or boundary

`ui/common/AnchoredDragSelection.kt`, `ui/common/PointerInputWhile.kt`, `ui/common/DirectionalSwipe.kt`, `ui/conversation/messages/MessageBubbleDoubleTapSeek.kt`, `MessageBubble.kt` row chain
