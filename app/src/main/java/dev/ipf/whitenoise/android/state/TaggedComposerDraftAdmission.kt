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

private const val TAGGED_DRAFT_ID_PREFIX = "tagged-caption-"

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
): SendSummaryFfi? {
    val draft =
        capture?.takeIf {
            it.recoveryDraft
                ?.textFieldValue
                ?.text
                ?.isNotBlank() == true
        } ?: return null
    val source =
        draft.recoveryDraft
            ?.textFieldValue
            ?.text
            .orEmpty()
            .trim()
    val account = draft.accountRef
    val group = draft.groupIdHex
    composerDraftExpansionBridge.flushText(account, group)
    return withStoredDraftAdmission(account, group) {
        val saved = marmotIo { selectedMessageDraft(account, group).draft }
        val current = messageDraftRepository.coordinated.isTextCurrent(account, group, draft.generation)
        if (!current) return@withStoredDraftAdmission null
        // Recovery may have cleared the selected save after the editor captured it for this tap.
        val matchingSave =
            checkNotNull(saved?.takeIf { it.content.trim() == source }) { "Tagged composer save changed" }
        val transformed = text.takeUnless { it == source }
        recoverTaggedDraftSave(account, group, matchingSave, replyTarget, transformed) ?: run {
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
    val canRecover = textPublisher == null && customEmojiSender == null && Nip30Emoji.shortcodesIn(text).isNotEmpty()
    if (!canRecover) return null
    return appState.recoverOrRecordTaggedComposerDraft(capture, text, token = null, replyTarget = replyTarget)
}

/** Finds the same saved draft even if the editor that started the original send was stopped. */
private suspend fun WhiteNoiseAppState.recoverTaggedDraftSave(
    account: String,
    group: String,
    draft: SelectedMessageDraftContentFfi,
    replyTarget: String?,
    transformed: String?,
): SendSummaryFfi? {
    val registry = attachmentCollections
    val restored = withContext(Dispatchers.IO) { registry.journaledFor(account, group) }
    val live = registry.operations.value.values
    val receipts =
        (restored + live)
            .sortedByDescending { it.createdAtMs }
            .asSequence()
            .filter { it.accountRef == account && it.groupIdHex == group && it.id.startsWith(TAGGED_DRAFT_ID_PREFIX) }
            .mapNotNull { it.sentCaption }
            .filter { it.draftCreatedAtMs == draft.createdAtMs && it.draftUpdatedAtMs == draft.updatedAtMs }
            // An ordinary reply selection is in memory. A reopened composer may offer only its saved text.
            .filter { replyTarget == null || replyTarget == it.replyTarget }
            .filter {
                transformed == null || it.taggedContentDigest == taggedCaptionDigest(it.clientToken, transformed)
            }
    for (receipt in receipts) {
        // A terminal receipt owns no message. The adapter still refuses retry of that same token.
        val status = marmotIo { localSendStatus(account, group, receipt.clientToken) }
        val recovered = status.acceptedLocalSendSummary()
        if (recovered != null) return recovered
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
        }.also { appState.completeTaggedComposerDraft(token) }
}

/** The draft revision and the final say of the draft's owner for one text send. */
internal data class ComposerTextDraftAdmission(
    val draft: DraftSendClearToken?,
    /** Asked once, with nothing left to wait for before the pending message appears; false sends nothing. */
    val claimHandover: () -> Boolean = { true },
    /** The person edited this text to go out as it is, so its ends are not trimmed. */
    val exactText: Boolean = false,
    /** Journal the exact native source save even if this dictation carries no custom artwork. */
    val retainDictation: Boolean = false,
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
        val recovered = recoverTaggedComposerDraft(capture, text, replyTarget)
        if (recovered != null) return@untilSendCancelled ComposerSendInput(recovered, emptyList())
        val resolved = artwork.resolve()
        val hasArtwork = resolved.isNotEmpty()
        if (hasArtwork) requireComposerArtworkSendRow(optimisticKey)
        optimisticMessages[optimisticKey]?.takeUnless { it.mayHaveEmojiArtwork == hasArtwork }?.let { pending ->
            optimisticMessages[optimisticKey] = pending.copy(mayHaveEmojiArtwork = hasArtwork)
        }
        val admission =
            if ((hasArtwork || admissionDraft?.retainDictation == true) && customEmojiSender == null) {
                appState.recoverOrRecordTaggedComposerDraft(capture, text, token, replyTarget)
            } else {
                null
            }
        ComposerSendInput(admission, resolved)
    }
}

/** Commit the optimistic row before settling a retained dictation. Artwork sends settle their own receipt. */
internal fun ConversationController.recordComposerAcceptance(
    optimisticKey: String,
    summary: SendSummaryFfi,
    clientToken: String,
    draft: ComposerTextDraftAdmission?,
    input: ComposerSendInput,
) {
    recordOptimisticSendAcceptance(optimisticKey, summary)
    if (draft?.retainDictation == true && input.artwork.isEmpty() && input.recovered == null) {
        appState.completeTaggedComposerDraft(clientToken)
    }
}
