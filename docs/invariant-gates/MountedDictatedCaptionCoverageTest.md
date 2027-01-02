# MountedDictatedCaptionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/MountedDictatedCaptionCoverageTest.kt)

## Invariant

A definite pre-admission failure of a mounted photo or document returns the original dictated words once. Retry keeps the outgoing caption and attachment, and its durable acceptance clears only the matching restored draft. Newer typing and an intentional clear survive both boundaries. Switching accounts preserves the originating account’s recovery. A visible lock or expired background grace defers restoration until App Lock admits the session. Returning to an admitted foreground editor wakes recovery even when no device credential remains enrolled. In the background, recovery still requires permission for notification actions. An uncertain admission leaves only same-token Retry available. The admission test waits for the runtime status probe to finish before checking the empty draft.

[Admission and restart tests](../../app/src/test/java/dev/ipf/whitenoise/android/state/MountedCaptionAdmissionTest.kt) verify that the journal identifies the restored native draft save independently of the outgoing translation. This includes provider documents without a native file ID. A later save of identical text survives restart.

[Queued refusal tests](../../app/src/test/java/dev/ipf/whitenoise/android/state/MountedCaptionRefusalTest.kt) cover a journal write failure before native admission and both terminal refusals on the original token. A Retry invalidates any outstanding status read from the prior attempt.

## Owning primitive or boundary

`StagedAttachmentSender.sendDictation`, `ConversationAttachmentSeeding.kt`, `MountedDictatedCaption.restoreOnce`, `ComposerDraftExpansionBridge.writeDraftIfCurrent`, and `SentCaptionCapture.kt`.
