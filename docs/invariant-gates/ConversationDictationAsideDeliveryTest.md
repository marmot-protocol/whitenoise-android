# ConversationDictationAsideDeliveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationAsideDeliveryTest.kt)

## Invariant

A dictated Send that is still being checked, translated or prepared never makes a recording for another chat wait for the session slot. It goes on beside the slot and still ends in exactly one result: its message is handed over once, or its words are back in its own chat's draft and nothing was sent. A recording for the same chat waits for it, so one chat's messages arrive in the order they were spoken, and after a Send that did not arrive a later Send for that chat keeps its words for review. Cancel, Paste and Send act on the dictation the controls show: a recording that went ahead of an older one keeps them, and the older one is not discarded in its place. A Send that comes back to the slot while the recorder before it is still closing gets the foreground service once that recorder is closed.

## Owning primitive or boundary

`audio/ConversationDictationControllerAsideDelivery.kt` `stepAsideForWaitingRecording`, `returnAsideDelivery` and `settleAsideDelivery`, with `controlledFollowUp` in `audio/ConversationDictationControllerFollowUp.kt` and `leaseReturnedSend` in `audio/ConversationDictationAsideDeliveryEvents.kt`
