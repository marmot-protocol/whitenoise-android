# ConversationInitialTimelineBackfillTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationInitialTimelineBackfillTest.kt)

## Invariant

Sparse agent startup counts visible transcript rows toward 15 and respects history exhaustion. Hidden-only growth does not improve the opening window. The existing empty-transcript recovery stops on renderable content, exhaustion, unchanged data, or loss of ownership.

## Owning primitive or boundary

`state/ConversationAgentStartupContext.kt` and `ui/conversation/ConversationInitialTimelineBackfill.kt`
