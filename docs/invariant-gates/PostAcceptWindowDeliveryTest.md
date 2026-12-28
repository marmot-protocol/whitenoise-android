# PostAcceptWindowDeliveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PostAcceptWindowDeliveryTest.kt)

## Invariant

A whole-window timeline reload never leaves a window replacement the subscription already received unrendered. With a conversation window installed the reload re-applies that window at once, without waiting on a separate native read, so a message that arrives around Join shows without another message.

## Owning primitive or boundary

`state/ConversationControllerTimelinePage.kt` `refreshCurrentTimeline` and `state/ConversationController.kt` `applyTimelinePage`
