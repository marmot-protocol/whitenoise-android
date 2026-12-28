# AgentQuestionDraftCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentQuestionDraftCoverageTest.kt)

## Invariant

CON-110. The ordinary part of an unfinished answer to an agent's question survives scrolling, leaving the chat, Activity recreation, an account switch and a failed or unsettled send. It ends when the question closes, the chat is removed or its account signs out or is wiped, and another account never sees it. Secret text and options stay with the card, never reach saved state and are cleared when the app stops. A question that changes secrecy starts empty and a withdrawn option is unticked.

## Owning primitive or boundary

`ui/conversation/agent/AgentQuestionDrafts.kt`, `ui/conversation/agent/AgentQuestionSend.kt`, `ui/conversation/agent/AgentQuestionCard.kt`, `ui/conversation/agent/AgentSettlementEffect.kt`, `state/RetainedConversationStates.kt`, `state/PendingExternalTreeInvites.kt`, `state/GroupLocalRemoval.kt`, `state/RemovedMessagePlaybackPurge.kt` and `core/agent/AgentItemBodyParser.kt`
