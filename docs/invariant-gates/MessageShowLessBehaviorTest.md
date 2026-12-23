# MessageShowLessBehaviorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageShowLessBehaviorTest.kt)

## Invariant

Read More expands the rendered message in place under either chat default. Long-press Show less collapses the same bubble and stays unavailable for short or failed messages.

## Owning primitive or boundary

`ui/conversation/messages/MessageBubble.kt` and the message action menu
