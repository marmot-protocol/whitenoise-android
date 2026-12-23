# MediaReplyDraftAdmissionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MediaReplyDraftAdmissionCoverageTest.kt)

## Invariant

Staged attachment replies match their authoritative native draft across PDF/video metadata scrubbing (via remembered pre-scrub `nativeDraftBody` and `nativeDraftAttachmentId`), agent auto-addressed captions (via pre-address `draftCaption` threaded from `confirmAndSend`), repeated picks of a shared `document-*` composer draft attachment (staging distinct `document-*` IDs), and file-backed (>32 MiB) or stored-draft attachments (kept via `Retained` without heap reads, sharing the single-message reply batch budget, admitting via `sendPreparedMediaReplyWithClientToken` ahead of `isDraftStored`, and keeping reply draft cleanup out of standalone stored-draft acceptance tracking); rollback and post-acceptance reconciliation under concurrent draft edits restore carried-over reply targets and remove still-matching sent rows while preserving newer captions, independent targets, and independently changed attachments; genuine concurrent draft edits continue to fail closed; and outgoing display names clamp within both 120 UTF-16 chars and MDK V2's 255 UTF-8 byte ceiling on code-point boundaries.

## Owning primitive or boundary

`state/MediaReplyDraft.kt`, `state/MediaReplyDraftMatching.kt`, `state/MediaReplyDraftReconciliation.kt`, `state/DraftFilesUpload.kt`, `state/SentCaptionCapture.kt`, `state/ConversationControllerMedia.kt`, `state/AgentModelMediaSend.kt`, `state/PendingAttachment.kt`, `state/ConversationController.kt`, `ui/conversation/ConversationStagedAttachments.kt`, `ui/conversation/ConversationMediaSender.kt`, `ui/conversation/ConversationAttachmentSeeding.kt`, `media/MediaDisplayName.kt`, `media/MediaPipeline.kt`
