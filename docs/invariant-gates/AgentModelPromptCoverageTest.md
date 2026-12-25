# AgentModelPromptCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentModelPromptCoverageTest.kt)

## Invariant

The composer checks the outgoing recipient preview before model admission. Typed, keyboard and plain dictation sends keep the draft until the addressed agent settles the exact model request in its current session. Only an explicit choice steers a matching active turn.

Accepting the agent's current model sends a held draft only when Send was held for that exact choice and the draft, recipients, reply and attachments are unchanged. The button reads "Send with" and the model exactly when its tap leads to that send: the held Send still goes out from the same composer with the same outgoing text and choices, by the same check that releases it, and no other agent on the draft still needs its own recovery. The outgoing text is what Send would deliver now, so a pending translation counts as none. A reply change or dictation in the composer ends the held Send's ownership, and both are Compose state, so the label sees them at once. Otherwise it reads "Use" and the model. Send holds a draft only when it could go out now, so a held draft is never waiting on attachments that are still being prepared; `ComposerAttachmentPreparationCoverageTest` owns that check.

## Owning primitive or boundary

`ui/conversation/composer/ComposerBar.kt`, `state/AgentMessageTargetSend.kt`, `state/AgentRequestProgress.kt`, `state/AgentModelPromptSend.kt`, `state/MountedComposerTextSend.kt`, `state/DraftSend.kt`, and for held sends `state/AgentModelHeldSend.kt` and `ui/conversation/agent/AgentModelComposerNotice.kt`
