# MountedDictatedCaptionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/MountedDictatedCaptionCoverageTest.kt)

## Invariant

A definite pre-admission failure of a mounted photo or document returns the original dictated words once. Retry keeps the outgoing caption and attachment, and its durable acceptance clears only the matching restored draft. Newer typing and an intentional clear survive both boundaries. Switching accounts preserves the originating account’s recovery. An uncertain admission leaves only same-token Retry available.

[Admission and restart tests](../../app/src/test/java/dev/ipf/whitenoise/android/state/MountedCaptionAdmissionTest.kt) verify that the journal identifies the restored native draft save independently of the outgoing translation. A later save of identical text survives restart.

## Owning primitive or boundary

`StagedAttachmentSender.sendDictation`, `ConversationAttachmentSeeding.kt`, `MountedDictatedCaption.restoreOnce`, `ComposerDraftExpansionBridge.writeDraftIfCurrent`, and `SentCaptionCapture.kt`.
