# ConversationInboundVisibilityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationInboundVisibilityCoverageTest.kt)

## Invariant

A new inbound visibility sample can complete once for its own presentation frame. A settings cover cancels a pending sample, and arrivals or coalesced batches from before the transcript returned cannot restart it. Superseded frames cannot settle a newer sample.

## Owning primitive or boundary

`state/InboundMessageVisibilityTiming.kt`, used by incremental timeline commits and `ui/conversation/ConversationForegroundPresentation.kt`
