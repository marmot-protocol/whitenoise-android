# ForwardVisibleSelectionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/ForwardVisibleSelectionTest.kt)

## Invariant

Visible-set toggles preserve destinations outside that set, normalize duplicate/case variants, and leave selection unchanged for an empty result.

## Owning primitive or boundary

`ui/conversation/messages/ForwardMessagePicker.kt`
