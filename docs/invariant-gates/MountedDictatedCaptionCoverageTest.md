# MountedDictatedCaptionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/MountedDictatedCaptionCoverageTest.kt)

## Invariant

A definite pre-admission failure of a mounted photo or document returns the original dictated words once. Retry keeps the outgoing caption and attachment, and its durable acceptance clears only the matching restored draft. Newer typing survives both boundaries.

## Owning primitive or boundary

`StagedAttachmentSender.sendDictation`, `ConversationAttachmentSeeding.kt`, `MountedDictatedCaption.restoreOnce`, and `ComposerDraftExpansionBridge.restoreCaption`.
