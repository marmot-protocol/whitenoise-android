# MediaRetryRecoveryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MediaRetryRecoveryCoverageTest.kt)

## Invariant

Only a deliberate Retry lifts a content's decode refusal; a cached native state read expires with the media cache revision, Retry and Cancel; a video decode failure offers Retry without deleting a still-valid cached file; every media reply (voice, contact, and captured photo/file shelf replies) admits through `sendPreparedMediaReplyWithClientToken` so Retry never fails on composer draft drift while composer settlement guards cleanup with captured draft generation, caption ownership, and reply selection so newer composer drafts and staged attachments survive Retry; `MediaFileBubble` gates its native progress subscription off `Available` and undelivered file cards; composable transfer-state observers route through `rememberAttachmentTransferStateFlow` (`RememberAbandonmentGuard` + `DisposableEffect(guard)`); and `KeptAttachmentPresentations` disposes its native progress collector while cached (clearing prior samples before any later eviction) and omits global `mediaCacheRevision` from the subscription key.

## Owning primitive or boundary

`MediaRefusalLedger.forgive`, `attachmentNativeState`, `DraftFilesUpload.kt` (`publishRetainedMedia`) in `state`, `ConversationStagedAttachments.kt`, `ConversationMediaDraft.kt`, `KeptAttachmentPresentations.kt` in `ui/conversation`, and `AttachmentTransferObserver.kt`, `VideoViewerSurface`, `MediaFileBubble`, `FileCardNativeProgress` in `ui/conversation/media`
