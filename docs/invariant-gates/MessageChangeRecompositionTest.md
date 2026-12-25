# MessageChangeRecompositionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/MessageChangeRecompositionTest.kt)

## Invariant

A reaction, edit, or deletion redraws the bubble of the message it changes and no other visible bubble. Poll bubbles are an exception and still redraw when any message in the chat is deleted, because their action check reads the whole deletion set. This test does not cover polls. The changed message shows the change. Its open menu closes on deletion, its selection mark stays through a reaction and an edit, and a reply that is not confirmed yet keeps quoting its current text.

## Owning primitive or boundary

`ui/conversation/messages/MessageBubbleLiveState.kt`
