# AgentModelPromptCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentModelPromptCoverageTest.kt)

## Invariant

The composer checks the outgoing recipient preview before model admission. Typed, keyboard and plain dictation sends keep the draft until the addressed agent settles the exact model request in its current session. Only an explicit choice steers a matching active turn. A request sent while the chat listens for agent replies, such as an unanswered Stop, keeps the history read that confirms a model to the newest page. After a stream gap or a reopen, that request goes back to the full read.

## Owning primitive or boundary

`ui/conversation/composer/ComposerBar.kt`, `state/AgentMessageTargetSend.kt`, `state/AgentRequestProgress.kt`, `state/AgentModelPromptSend.kt`, `state/MountedComposerTextSend.kt` and `state/DraftSend.kt`
