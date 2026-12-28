# ConversationGroupSubscriptionOwnershipTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationGroupSubscriptionOwnershipTest.kt)

## Invariant

A conversation subscription opened on the MDK dispatcher stays owned until it reaches its caller. When cancellation stops that delivery, the opener closes the handle exactly once. A delivered handle is closed only by the conversation or invite-confirmation cleanup that received it.

## Owning primitive or boundary

`state/ConversationLiveSubscriptions.kt` `openOwnedAcrossDispatch` and `ConversationLiveSubscriptions.bind`
