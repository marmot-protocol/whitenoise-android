# AgentModelPromptCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AgentModelPromptCoverageTest.kt)

## Invariant

The composer rejects a known model refusal before a Send may wait for the outgoing recipient preview, while a model check still reading the recipients lets the Send wait. Answering a model choice with Use or Dismiss ends a Send still waiting, and a send that only uses up the last choice does not, so no path publishes a draft without a separate Send. Typed, keyboard and plain dictation sends keep the draft until the addressed agent settles the exact model request in its current session. Only an explicit choice steers a matching active turn. A request sent while the chat listens for agent replies, such as an unanswered Stop, keeps the history read that confirms a model to the newest page. After a stream gap or a reopen, that request goes back to the full read.

No send path keeps a draft for an unconfirmed model or sends one on a recovery. Enter and the Send button run one submit, whose model check carries only the outgoing text and whether the draft's choices allow a prompt, so keyboard Send does what the disabled Send button does: it leaves the draft in the composer. The prompt the composer hands on carries no release. The composer's check and native admission both decide with `AgentModelChange.allowsPrompt`, and dictation, captions, queued media and Retry all pass native admission. Accepting the agent's current model only confirms it, so its button reads "Use" and the model, and the person sends the draft with a separate Send. `ComposerUnconfirmedModelSendTest` and `ComposerAttachmentPreparationCoverageTest` run that sequence on the real composer for text and for attachments.

## Owning primitive or boundary

`ui/conversation/composer/ComposerBar.kt`, `ui/conversation/composer/ComposerModelSendCheck.kt`, `ui/conversation/agent/ComposerAgentChrome.kt`, `state/AgentMessageTargetSend.kt`, `state/AgentRequestProgress.kt`, `state/AgentModelPromptSend.kt`, `state/MountedComposerTextSend.kt`, `state/DraftSend.kt` and `ui/conversation/agent/AgentModelComposerNotice.kt`
