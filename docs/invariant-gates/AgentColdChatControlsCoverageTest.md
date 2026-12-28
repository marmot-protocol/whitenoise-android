# AgentColdChatControlsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentColdChatControlsCoverageTest.kt)

## Invariant

Cold positively seeded active member chats show and admit non-secret agent controls (composer Stop, Needs-you bar, model selector, model-change retry, and `sendAgentRequest`) immediately via `canSendAgentControl` without waiting for `membersVerified`, while preserving `inviteAcceptanceResolutionPending`, `showsBlockedLeave`, `outboundBlockedByBlockOrInvite`, `window.allowsSend`, and verified-roster secret-answer checks (`allowsSecretAnswerTo` and live `secretAnswersAllowed`).

## Owning primitive or boundary

`state/ConversationControllerAgentRequests.kt` `canSendAgentControl`, `AgentComposerSelector.kt`, `AgentComposerStop.kt`, `AgentModelComposerNotice.kt`, `AgentRunningBar.kt`
