# ConversationDictationAsideDeliveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationAsideDeliveryTest.kt)

## Invariant

A dictated Send that is still being checked, translated or prepared never makes a recording for another chat wait for the session slot. It goes on beside the slot and still ends in exactly one result: its message is handed over once, or its words are back in its own chat's draft and nothing was sent. A recording for the same chat waits for it, so one chat's messages arrive in the order they were spoken, and after a Send that did not arrive a later Send for that chat keeps its words for review. Cancel, Paste and Send act on the dictation the controls show: a recording that went ahead of an older one keeps them, and the older one is not discarded in its place. A tap on controls that were painted before the slot changed hands does nothing, whether it is Cancel, Paste, Send, Dismiss, Retry or Continue. A Send that comes back to the slot while the recorder before it is still closing keeps that recorder's foreground service when it is closed, without a stop and a new start in between. A recorder that closes only after the recording that waited behind it took the slot still ends the wait for its service: the dictation in the slot keeps the service, or it stops, and a later Dictate starts. The cases for the controls and the service are in `ConversationDictationAsideHandoffTest` and `ConversationDictationStaleControlsTest`.

## Owning primitive or boundary

`audio/ConversationDictationControllerAsideDelivery.kt` `stepAsideForWaitingRecording`, `returnAsideDelivery` and `settleAsideDelivery`, with `controlledFollowUp` in `audio/ConversationDictationControllerFollowUp.kt` and `keepLeaseForReturnedSend` in `audio/ConversationDictationAsideDeliveryEvents.kt` `runShownCommand` in `audio/ConversationDictationCommandOwner.kt`, and `settleSupersededCaptureClosure` in `audio/ConversationDictationControllerLifecycle.kt`
