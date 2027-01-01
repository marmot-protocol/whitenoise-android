# ConversationDictationAsideDeliveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationAsideDeliveryTest.kt)

## Invariant

A dictated Send that is still being checked, translated or prepared never makes a recording for another chat wait for the session slot. It goes on beside the slot and still ends in exactly one result: its message is handed over once, or its words are back in its own chat's draft and nothing was sent. A recording for the same chat waits for it, so one chat's messages arrive in the order they were spoken, and after a Send that did not arrive a later Send for that chat keeps its words for review. No Dictate records for a chat whose Send is beside the slot, from the composer's queue as little as from a fresh start. Cancel, Paste and Send act on the dictation the controls show: a recording that went ahead of an older one keeps them, and the older one is not discarded in its place. A tap on controls that were painted before the slot changed hands does nothing, whether it is Cancel, Paste, Send, Dismiss, Retry or Continue. The slot does not change hands while the recorder of the dictation that left it is still closing, so the service keeps its microphone type until that recorder is closed. Then the recording or Send that waited takes the slot under the same service, without a stop and a new start in between, and a later Dictate starts. The cases for the controls and the service are in `ConversationDictationAsideHandoffTest` and `ConversationDictationStaleControlsTest`.

## Owning primitive or boundary

`audio/ConversationDictationControllerAsideDelivery.kt` `stepAsideForWaitingRecording`, `returnAsideDelivery` and `settleAsideDelivery`, with `controlledFollowUp` and `canQueueDictation` in `audio/ConversationDictationControllerFollowUp.kt`, `keepLeaseForNextInSlot` and `takeSlotAfterCaptureClosed` in `audio/ConversationDictationAsideDeliveryEvents.kt`, `promoteFollowUp` in `audio/ConversationDictationFollowUpSettlement.kt`, and `runShownCommand` in `audio/ConversationDictationCommandOwner.kt`
