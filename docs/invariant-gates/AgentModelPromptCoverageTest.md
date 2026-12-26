# AgentModelPromptCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentModelPromptCoverageTest.kt)

## Invariant

The composer checks the outgoing recipient preview before model admission. Typed, keyboard and plain dictation sends keep the draft until the addressed agent settles the exact model request in its current session. Only an explicit choice steers a matching active turn. A request sent while the chat listens for agent replies, such as an unanswered Stop, keeps the history read that confirms a model to the newest page. After a stream gap or a reopen, that request goes back to the full read.

Accepting the agent's current model sends a held draft only when Send was held for that exact choice and the draft, recipients, reply and attachments are unchanged. The button reads "Send with" and the model exactly when its tap leads to that send: the held Send still goes out from the same composer with the same outgoing text and choices, and no other agent on the draft still needs its own recovery. The label, the release and the claim share one check, so a release the label called "Use" drops the held Send and it can never go out later on its own. The outgoing text is what Send would deliver now, so a pending translation counts as none. Otherwise it reads "Use" and the model.

Every input the held Send's owner and that check read is Compose state, or derived from it, so the label sees each change at once: the draft revision, the reply, the composer target, dictation, a pending agent answer and the staged attachments' picks and edits. A guard lists the owner's fields and the state behind each, and fails when a new field is added until its backing state is checked. The controller's cleared and teardown flags stay plain because they only turn true, which ends the owner for good, and the release and the claim read them live. Send holds a draft only when it could go out now, so a held draft is never waiting on attachments that are still being prepared; `ComposerAttachmentPreparationCoverageTest` owns that check.

## Owning primitive or boundary

`ui/conversation/composer/ComposerBar.kt`, `state/AgentMessageTargetSend.kt`, `state/AgentRequestProgress.kt`, `state/AgentModelPromptSend.kt`, `state/MountedComposerTextSend.kt`, `state/DraftSend.kt`, and for held sends `state/AgentModelHeldSend.kt` and `ui/conversation/agent/AgentModelComposerNotice.kt`
