package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.ui.conversation.finishCollectionDraftCleanup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val TAGGED_DRAFT_ID_PREFIX = "tagged-caption-"

/**
 * Journals the exact native composer save before a tagged send can be accepted. If the process stopped between
 * acceptance and draft cleanup, a new tap on that same save recovers its recorded token. A null [token] only
 * probes existing receipts, including when artwork no longer exists. No draft text is journaled.
 */
internal suspend fun WhiteNoiseAppState.recoverOrRecordTaggedComposerDraft(
    capture: DraftSendClearToken?,
    text: String,
    token: String?,
    replyTarget: String?,
    dictationSave: ComposerSave? = null,
): SendSummaryFfi? {
    val source =
        capture
            ?.recoveryDraft
            ?.textFieldValue
            ?.text
            ?.trim()
            .orEmpty()
    if (capture == null || source.isEmpty()) {
        check(dictationSave == null) { "Missing dictated source" }
        return null
    }
    val account = capture.accountRef
    val group = capture.groupIdHex
    val plainProbe = token == null && Nip30Emoji.shortcodesIn(text).isEmpty()
    // Only an explicit Send of the restored source can duplicate a prior plain or translated dictation.
    if (plainProbe && source != text.trim()) return null
    if (!plainProbe) composerDraftExpansionBridge.flushText(account, group)
    return withStoredDraftAdmission(account, group) {
        val entries = taggedSaves(account, group)
        if (plainProbe && entries.isEmpty()) return@withStoredDraftAdmission null
        if (plainProbe) composerDraftExpansionBridge.flushText(account, group)
        val saved = marmotIo { selectedMessageDraft(account, group).draft }
        val current = messageDraftRepository.coordinated.isTextCurrent(account, group, capture.generation)
        if (!current && dictationSave == null) return@withStoredDraftAdmission null
        val matchingSave = verifiedComposerSave(saved, source, dictationSave)
        val transformed = text.takeUnless { it == source }
        recoverTaggedDraftSave(matchingSave, replyTarget, transformed, entries) ?: run {
            if (token != null) {
                val caption =
                    CollectionSentCaption(
                        token,
                        matchingSave.createdAtMs,
                        matchingSave.updatedAtMs,
                        replyTarget,
                        taggedCaptionDigest(token, text),
                    )
                recordTaggedDraftSave(account, group, caption)
            }
            null
        }
    }
}

/** Checks ownership before looking up artwork that might have been changed or removed since acceptance. */
internal suspend fun ConversationController.recoverTaggedComposerDraft(
    capture: DraftSendClearToken?,
    text: String,
    replyTarget: String?,
): SendSummaryFfi? {
    val canRecover = textPublisher == null && customEmojiSender == null
    if (!canRecover) return null
    return appState.recoverOrRecordTaggedComposerDraft(capture, text, token = null, replyTarget = replyTarget)
}

/** Finds the same saved draft even if the editor that started the original send was stopped. */
private suspend fun WhiteNoiseAppState.recoverTaggedDraftSave(
    draft: SelectedMessageDraftContentFfi,
    replyTarget: String?,
    transformed: String?,
    entries: List<AttachmentCollectionOperation>,
): SendSummaryFfi? {
    val save = ComposerSave(draft.createdAtMs, draft.updatedAtMs)
    for (entry in entries) {
        val receipt = entry.sentCaption ?: continue
        // A reopened composer may offer only its saved source, without the old reply or translation.
        val sameReply = replyTarget == null || replyTarget == receipt.replyTarget
        val sameBody =
            transformed == null || receipt.taggedContentDigest == taggedCaptionDigest(receipt.clientToken, transformed)
        if (save.matches(receipt) && sameReply && sameBody) {
            val status = marmotIo { localSendStatus(entry.accountRef, entry.groupIdHex, receipt.clientToken) }
            status.acceptedLocalSendSummary()?.let { return it }
        }
    }
    return null
}

/** Registers a cleanup-only record under the existing draft journal and account-removal fence. */
private suspend fun WhiteNoiseAppState.recordTaggedDraftSave(
    account: String,
    group: String,
    caption: CollectionSentCaption,
) {
    val registry = attachmentCollections
    val token = caption.clientToken
    val admission = registry.admissions.begin(account, group)
    val now = registry.now()
    val chunk = CollectionChunk(token, 0, emptyList(), false, token, CollectionChunkState.UPLOADING)
    val record =
        AttachmentCollectionOperation(
            "$TAGGED_DRAFT_ID_PREFIX$token",
            account,
            group,
            emptyList(),
            listOf(chunk),
            now,
            now,
            cleanupOnly = true,
            sentCaption = caption,
        )
    try {
        val recorded =
            withContext(Dispatchers.IO) {
                // An account switch lets the send finish (#5666); sign-out and wipe end it.
                registry.start(record, admission) {
                    isActive && accounts.any { it.label == account && !it.signedOut }
                }
            }
        check(recorded) { "Could not record the tagged draft before admission" }
    } finally {
        registry.admissions.release(admission)
    }
}

/** Compares transformed send intent without persisting any of the outgoing text. */
private fun taggedCaptionDigest(
    token: String,
    text: String,
): String = sha256("$token\u0000$text".encodeToByteArray()).toHex()

/** A restored tagged caption displayed by the editor must remain probeable until its Send tap settles. */
internal fun WhiteNoiseAppState.deferRestoredTaggedCaptionCleanup(operation: AttachmentCollectionOperation): Boolean {
    if (!operation.paused || !operation.id.startsWith(TAGGED_DRAFT_ID_PREFIX)) return false
    val account = operation.accountRef
    val group = operation.groupIdHex
    return draftSnapshotFor(account, group) != null ||
        composerDraftExpansionBridge.sentPresentation.pendingCaptionFor(account, group) != null
}

/** Reuses the existing exact-save cleanup; the journal stays recoverable if cleanup is interrupted. */
internal fun WhiteNoiseAppState.completeTaggedComposerDraft(token: String) {
    val registry = attachmentCollections
    val id = "$TAGGED_DRAFT_ID_PREFIX$token"
    val receipt = registry.operations.value[id] ?: return
    if (receipt.sentCaption == null || receipt.needsStoredDraftCleanup) return
    registry.update(id) {
        it.withChunkState(token, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, registry.now())
    } ?: return
    mutationsScope.launch { finishCollectionDraftCleanup(id) }
}

/** Recovers an already accepted composer draft before uploading and preserves its receipt until draft cleanup. */
@Suppress("LongParameterList") // Mirrors the composer send's account, reply, token and cancellation boundary.
internal suspend fun ConversationController.publishTaggedComposerText(
    account: String,
    replyTarget: String?,
    text: String,
    token: String,
    retrying: Boolean,
    artwork: List<LocalEmojiArtwork>,
    ensureCurrent: suspend () -> Unit,
    publishLock: EmojiPublishLock,
): SendSummaryFfi {
    val groupId = group.groupIdHex
    return appState
        .marmotIo(MarmotTraceSection.TEXT_SEND) {
            sendTextWithCustomEmoji(
                account,
                groupId,
                text,
                artwork,
                appState.emojiUploads,
                token,
                ensureCurrent = ensureCurrent,
                publishLock = publishLock,
                replyTarget = replyTarget,
                probeExistingAdmission = retrying,
                uploadArtwork = { missing ->
                    appState.marmotTransfer(MarmotTraceSection.MEDIA_UPLOAD) {
                        uploadEmojiArtwork(account, groupId, missing)
                    }
                },
            )
        }
}

/** The draft revision and the final say of the draft's owner for one text send. */
internal data class ComposerTextDraftAdmission(
    val draft: DraftSendClearToken?,
    /** Asked once, with nothing left to wait for before the pending message appears; false sends nothing. */
    val claimHandover: () -> Boolean = { true },
    /** The person edited this text to go out as it is, so its ends are not trimmed. */
    val exactText: Boolean = false,
    /** Journal the exact native source save even if this dictation carries no custom artwork. */
    val dictationSave: ComposerSave? = null,
)

/** What a send publishes for [text]. Only text the person edited for sending keeps the white space at its ends. */
internal fun ComposerTextDraftAdmission?.publishedText(text: String): String {
    val exact = this?.exactText == true
    return if (exact) text else text.trim()
}

/**
 * The reply this text send publishes, resolved together with the owner's handover so both still hold in the
 * frame the pending message is added. A failure sends nothing and keeps the composer as it is.
 */
internal fun ConversationController.replyTargetForHandover(
    consumeReply: Boolean,
    draft: ComposerTextDraftAdmission?,
): Result<String?> =
    replyTargetForSend(replyingTo?.messageIdHex?.takeIf { consumeReply }).mapCatching { target ->
        check(draft == null || draft.claimHandover()) { "the draft was taken back before the handover" }
        target
    }

/** The next send stage: already accepted, or the artwork needed for a new submission. */
internal data class ComposerSendInput(
    val recovered: SendSummaryFfi?,
    val artwork: List<LocalEmojiArtwork>,
    val guarded: Boolean = false,
)

/** An accepted draft does not need to look up, upload or resolve its artwork again. */
internal suspend fun ConversationController.composerInput(
    optimisticKey: String,
    admissionDraft: ComposerTextDraftAdmission?,
    text: String,
    replyTarget: String?,
    token: String,
    artwork: SendEmojiArtwork,
): ComposerSendInput {
    requireOptimisticSendNotCancelled(optimisticKey)
    return untilSendCancelled(optimisticKey) {
        val capture = admissionDraft?.draft
        val recovered =
            if (admissionDraft?.dictationSave == null) recoverTaggedComposerDraft(capture, text, replyTarget) else null
        if (recovered != null) return@untilSendCancelled ComposerSendInput(recovered, emptyList())
        val resolved = artwork.resolve()
        val hasArtwork = resolved.isNotEmpty()
        if (hasArtwork) requireComposerArtworkSendRow(optimisticKey)
        optimisticMessages[optimisticKey]?.takeUnless { it.mayHaveEmojiArtwork == hasArtwork }?.let { pending ->
            optimisticMessages[optimisticKey] = pending.copy(mayHaveEmojiArtwork = hasArtwork)
        }
        val admission =
            if ((hasArtwork || admissionDraft?.dictationSave != null) && customEmojiSender == null) {
                appState.recoverOrRecordTaggedComposerDraft(
                    capture,
                    text,
                    token,
                    replyTarget,
                    admissionDraft?.dictationSave,
                )
            } else {
                null
            }
        val guarded = admissionDraft?.dictationSave != null || appState.hasTaggedReceipt(token)
        ComposerSendInput(admission, resolved, guarded)
    }
}
