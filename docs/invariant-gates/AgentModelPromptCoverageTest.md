# AgentModelPromptCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentModelPromptCoverageTest.kt)

## Invariant

The composer checks the outgoing recipient preview before model admission. Typed, keyboard and plain dictation sends keep the draft until the addressed agent settles the exact model request in its current session. Only an explicit choice steers a matching active turn.

## Owning primitive or boundary

`ui/conversation/composer/ComposerBar.kt`, `state/AgentMessageTargetSend.kt`, `state/AgentRequestProgress.kt`, `state/AgentModelPromptSend.kt`, `state/MountedComposerTextSend.kt` and `state/DraftSend.kt`
