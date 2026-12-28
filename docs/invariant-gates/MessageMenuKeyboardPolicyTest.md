# MessageMenuKeyboardPolicyTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageMenuKeyboardPolicyTest.kt)

## Invariant

The keyboard policy restores a prior keyboard once unless Reply/Edit own the raise or Select keeps it closed; cancellation discards the pending intent, and search retains its focus owner.

## Owning primitive or boundary

`ui/conversation` message menu
