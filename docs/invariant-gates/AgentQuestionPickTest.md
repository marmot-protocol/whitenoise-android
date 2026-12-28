# AgentQuestionPickTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentQuestionPickTest.kt)

## Invariant

CON-058 and CON-096. Choosing a message option drafts an answer addressed to the asking agent once in a group and leaves direct replies plain. Literal code does not address the agent. Leading tables keep their columns and pending taps cannot overwrite a newer draft (AgentQuestionPickConcurrencyTest). ComposerAttachmentPreparationCoverageTest guards button and keyboard Send during a pending answer. No tap sends the message.

## Owning primitive or boundary

`ui/conversation/agent/AgentQuestionPick.kt`, `ui/conversation/agent/AgentAnswerDraft.kt`, `core/agent/AgentMessageAddress.kt`
