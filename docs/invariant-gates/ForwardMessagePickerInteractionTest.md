# ForwardMessagePickerInteractionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/ForwardMessagePickerInteractionTest.kt)

## Invariant

Scoped bulk selection preserves destinations outside the visible set, is disabled for incomplete data, and search collapses without saved picker state.

## Owning primitive or boundary

`ui/conversation/messages/ForwardMessagePicker.kt`
