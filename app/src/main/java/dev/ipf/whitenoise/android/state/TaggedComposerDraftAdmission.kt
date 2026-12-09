package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.ui.conversation.finishCollectionDraftCleanup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAGGED_DRAFT_ID_PREFIX = "tagged-caption-"

/**
 * Journals the exact native composer save before a tagged send can be accepted. If the process stopped between
 * acceptance and draft cleanup, a new tap on that same save recovers its recorded token. A null [token] only
 * probes existing receipts, including when artwork no longer exists. No draft text is journaled.
 */
internal suspend fun WhiteNoiseAppState.recoverOrRecordTaggedComposerDraft(
    account: String,
    group: String,
    text: String,
    token: String?,
    replyTarget: String?,
): SendSummaryFfi? {
    val bridge = composerDraftExpansionBridge
    val generation = bridge.sentPresentation.pendingGenerationFor(account, group, text) ?: return null
    bridge.flushText(account, group)
    return withStoredDraftAdmission(account, group) {
        val saved = marmotIo { selectedMessageDraft(account, group).draft }
        val current = messageDraftRepository.coordinated.isTextCurrent(account, group, generation)
        if (!current) return@withStoredDraftAdmission null
        // Recovery may have cleared the selected save after the editor captured it for this tap.
        val matchingSave = checkNotNull(saved?.takeIf { it.content.trim() == text }) { "Tagged composer save changed" }
        recoverTaggedDraftSave(account, group, matchingSave, replyTarget) ?: run {
            if (token != null) recordTaggedDraftSave(account, group, matchingSave, token, replyTarget)
            null
        }
    }
}

/** Checks ownership before looking up artwork that might have been changed or removed since acceptance. */
internal suspend fun ConversationController.recoverTaggedComposerDraft(
    account: String,
    text: String,
    replyTarget: String?,
): SendSummaryFfi? {
    if (textPublisher != null || customEmojiSender != null || Nip30Emoji.shortcodesIn(text).isEmpty()) return null
    return appState.recoverOrRecordTaggedComposerDraft(
        account,
        group.groupIdHex,
        text,
        token = null,
        replyTarget = replyTarget,
    )
}

/** Finds the same saved draft even if the editor that started the original send was stopped. */
private suspend fun WhiteNoiseAppState.recoverTaggedDraftSave(
    account: String,
    group: String,
    draft: SelectedMessageDraftContentFfi,
    replyTarget: String?,
): SendSummaryFfi? {
    val registry = attachmentCollections
    val restored = withContext(Dispatchers.IO) { registry.journaledFor(account, group) }
    val live = registry.operations.value.values
    for (operation in (restored + live).sortedByDescending { it.createdAtMs }) {
        val receipt = operation.sentCaption ?: continue
        if (operation.accountRef != account || operation.groupIdHex != group ||
            !operation.id.startsWith(TAGGED_DRAFT_ID_PREFIX) ||
            receipt.draftCreatedAtMs != draft.createdAtMs || receipt.draftUpdatedAtMs != draft.updatedAtMs
        ) {
            continue
        }
        // An ordinary reply selection is in memory. A reopened composer may offer only its saved text.
        if (replyTarget != null && replyTarget != receipt.replyTarget) continue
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
    draft: SelectedMessageDraftContentFfi,
    token: String,
    replyTarget: String?,
) {
    val registry = attachmentCollections
    val admission = registry.admissions.begin(account, group)
    val epoch = mediaUploadSessionEpoch()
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
            sentCaption = CollectionSentCaption(token, draft.createdAtMs, draft.updatedAtMs, replyTarget),
        )
    try {
        val recorded =
            withContext(Dispatchers.IO) {
                registry.start(record, admission) {
                    shouldAcceptMediaUploadForAccount(account, epoch, activeAccountRef, mediaUploadSessionEpoch())
                }
            }
        check(recorded) { "Could not record the tagged draft before admission" }
    } finally {
        registry.admissions.release(admission)
    }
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
    val recovered = appState.recoverOrRecordTaggedComposerDraft(account, groupId, text, token, replyTarget)
    ensureCurrent()
    if (recovered != null) return publishLock { recovered }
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
            )
        }.also { appState.completeTaggedComposerDraft(token) }
}

/** The next send stage: already accepted, or the artwork needed for a new submission. */
internal data class ComposerSendInput(
    val recovered: SendSummaryFfi?,
    val artwork: List<LocalEmojiArtwork>,
)

/** An accepted draft does not need to look up, upload or resolve its artwork again. */
internal suspend fun ConversationController.composerInput(
    account: String,
    text: String,
    replyTarget: String?,
    artwork: SendEmojiArtwork,
): ComposerSendInput {
    val recovered = recoverTaggedComposerDraft(account, text, replyTarget)
    return ComposerSendInput(recovered, if (recovered == null) artwork.resolve() else emptyList())
}
