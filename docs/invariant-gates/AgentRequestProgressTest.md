# AgentRequestProgressTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentRequestProgressTest.kt)

## Invariant

CON-058, CON-059 and CON-072. An unanswered non-model request releases its control after 45 seconds, including across history restoration. Only a matching receipt from the intended agent clears the notice.

## Owning primitive or boundary

`state/AgentRequestProgress.kt`, `state/AgentNativeRequestHistory.kt`, `state/ConversationControllerAgentRequests.kt`, `ui/conversation/agent/AgentSettlementEffect.kt`
