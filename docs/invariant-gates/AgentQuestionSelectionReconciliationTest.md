# AgentQuestionSelectionReconciliationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentQuestionSelectionReconciliationTest.kt)

## Invariant

Waiting agent question cards clear stored option selections when a question changes secrecy or single/multiple selection mode, prune obsolete option ids on recomposition, and reject single-choice cardinality violations in both answer construction and submission.

## Owning primitive or boundary

`ui/conversation/agent/AgentQuestionCard.kt`, `ui/conversation/agent/AgentQuestionSend.kt`, `ui/conversation/agent/AgentItemPresentation.kt`
