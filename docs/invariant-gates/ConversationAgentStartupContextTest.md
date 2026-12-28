# ConversationAgentStartupContextTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationAgentStartupContextTest.kt)

## Invariant

A cold chat opens with 50 raw rows. When hidden agent items crowd out visible context, at most one wider read runs before the first authoritative page. The wider window must improve visible context and preserve the opening anchor. A stalled or too-late result leaves the original window usable.

## Owning primitive or boundary

`state/ConversationControllerSubscriptions.kt`, `state/ConversationTimelineSession.kt` and `state/ConversationAgentStartupContext.kt`
