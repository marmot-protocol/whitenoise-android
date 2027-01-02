package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sends a dictation as the mounted chat's ordinary text; its handover is the frame the message appears.
 * An edit opened since the Send refuses it, because its text was never meant to replace another message.
 */
internal suspend fun WhiteNoiseAppState.sendMountedDictationText(
    controller: ConversationController,
    request: ConversationDictationSendRequest,
): Boolean {
    val account = request.accountRef
    val group = request.groupIdHex
    val retained = request.reserveMountedText != null
    val revision = composerDraftGeneration(account, group)
    val sourceSave =
        if (retained) {
            composerDraftExpansionBridge.flushText(account, group)
            val saved = messageDraftRepository.draft(account, group).getOrNull()
            if (saved?.content != request.recoveryText) return false
            if (composerDraftGeneration(account, group) != revision) return false
            ComposerSave(saved.createdAtMs, saved.updatedAtMs, saved.replyToMessageIdHex)
        } else {
            null
        }
    return sendConversationText(
        controller,
        request.payload,
        onSendSettled = request.onTextSendSettled,
        allowEdit = false,
        dictationSave = sourceSave,
        claimHandover = {
            controller.editingMessageId == null &&
                (!retained || composerDraftGeneration(account, group) == revision) &&
                request.beginDispatch()
        },
        onAccepted = request.onPendingShown,
    )
}

/**
 * Sends the mounted draft after revalidating its recipient and pending model choice.
 * [claimHandover] is asked once, in the frame the pending message would appear; false publishes nothing.
 * An open edit publishes without asking it, so an owner that can take the text back passes [allowEdit] false.
 */
@Suppress("LongParameterList", "ReturnCount") // Missing account and a held model both leave the draft intact.
internal suspend fun WhiteNoiseAppState.sendConversationText(
    controller: ConversationController,
    text: String,
    onPresentationAccepted: (String) -> Unit = {},
    onSendSettled: (durablyAccepted: Boolean) -> Unit = {},
    allowAgentFollowUp: Boolean = false,
    composerPrompt: ComposerAgentPrompt? = null,
    allowEdit: Boolean = true,
    dictationSave: ComposerSave? = null,
    claimHandover: () -> Boolean = { true },
    onAccepted: () -> Unit = {},
): Boolean {
    val account = controller.boundAccountRef ?: return false
    val group = controller.group.groupIdHex
    val pendingClear = captureDraftForSend(account, group)
    val progress = controller.retainedAgentRequestProgress()
    val prompt =
        prepareAgentAddressedComposerPrompt(controller, progress, text, allowAgentFollowUp, composerPrompt)
            ?: return false
    var accepted = false
    var durablyAccepted = false
    val settle = {
        durablyAccepted = true
        prompt.modelChoices.forEach(progress::finishModelPrompt)
        pendingClear?.let { clearDraftAfterSuccessfulSend(it, textOnly = true) }
        onSendSettled(true)
    }
    val acceptedCallback =
        dictationSave?.let {
            MountedDictationAcceptance(ComposerTextDraftAdmission(pendingClear, dictationSave = it), settle)
        } ?: settle
    controller.send(
        text = prompt.text,
        draft =
            ComposerTextDraftAdmission(pendingClear, claimHandover, composerPrompt?.exactText == true, dictationSave),
        allowEdit = allowEdit,
        onPresentationAccepted = onPresentationAccepted,
        onAccepted = {
            accepted = true
            pendingClear?.let(composerDraftExpansionBridge::hideForPendingSend)
            onAccepted()
        },
        onDurablyAccepted = acceptedCallback,
        onTerminalFailure = {
            val toRestore = pendingClear.takeIf { accepted && !durablyAccepted }
            toRestore?.let(composerDraftExpansionBridge::restoreAfterTerminalFailure)
            onSendSettled(false)
        },
    )
    return durablyAccepted
}

/** A mounted dictation owns its visible recovery text until the pending row settles, even across account switches. */
internal class MountedDictationAcceptance(
    val retry: ComposerTextDraftAdmission,
    private val settle: () -> Unit,
) : () -> Unit {
    override fun invoke() = settle()
}

/** Identifies a selected native save without retaining its transcript or attachments across handover. */
internal data class ComposerSave(
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val reply: String? = null,
) {
    /** A newer save can have identical words. */
    fun matches(caption: CollectionSentCaption): Boolean {
        val sameCreation = createdAtMs == caption.draftCreatedAtMs
        return sameCreation && updatedAtMs == caption.draftUpdatedAtMs
    }
}

/** Only journaled sends require the account ownership checks at plain text admission. */
internal fun WhiteNoiseAppState.hasTaggedReceipt(token: String): Boolean {
    val id = "$TAGGED_DRAFT_ID_PREFIX$token"
    return id in attachmentCollections.operations.value
}

/** Reads both sources because the editor may open before the journal is adopted. */
internal suspend fun WhiteNoiseAppState.taggedSaves(
    account: String,
    group: String,
): List<AttachmentCollectionOperation> {
    val registry = attachmentCollections
    val restored = withContext(Dispatchers.IO) { registry.journaledFor(account, group) }
    return (restored + registry.operations.value.values)
        .filter { it.accountRef == account && it.groupIdHex == group && it.id.startsWith(TAGGED_DRAFT_ID_PREFIX) }
        .sortedByDescending { it.createdAtMs }
}

/** Never offer the source of a locally accepted translation as a new message on reopen. */
internal suspend fun WhiteNoiseAppState.unsentComposerDraft(
    account: String,
    group: String,
    generation: MessageDraftGeneration,
): Result<MessageDraftFfi?>? {
    val loaded = draftWriter.loadIfCurrent(account, group, generation) ?: return null
    return runCatchingCancellable {
        val draft = loaded.getOrThrow() ?: return@runCatchingCancellable null
        if (draft.content.isBlank()) return@runCatchingCancellable draft
        val save = ComposerSave(draft.createdAtMs, draft.updatedAtMs)
        for (operation in taggedSaves(account, group)) {
            val caption = operation.sentCaption?.takeIf(save::matches) ?: continue
            val status = marmotIo { localSendStatus(account, group, caption.clientToken) }
            if (status.acceptedLocalSendSummary() != null) {
                // The conditional native mutation preserves later edits and files. Journal cleanup can retry it.
                marmotIo { consumeCollectionDraftFiles(operation, emptyList(), caption) }
                return@runCatchingCancellable null
            }
        }
        draft
    }
}

/** A successful read can rule out an old receipt even after a failed autosave. Propagate read failures. */
internal suspend fun WhiteNoiseAppState.selectedComposerSave(
    capture: DraftSendClearToken,
    source: String,
    dictationSave: ComposerSave?,
    plainProbe: Boolean,
): SelectedMessageDraftContentFfi? {
    val account = capture.accountRef
    val group = capture.groupIdHex
    composerDraftExpansionBridge.flushText(account, group)
    val saved = marmotIo { selectedMessageDraft(account, group).draft }
    if (plainProbe && saved?.content?.trim() != source) return null
    val drafts = messageDraftRepository.coordinated
    val current = drafts.isTextCurrent(account, group, capture.generation)
    val attachmentsChanged = current && !drafts.isCurrent(account, group, capture.generation)
    return verifiedComposerSave(saved, source, dictationSave, current, attachmentsChanged)
}

/**
 * A queued send still owns its payload after a later edit replaces or clears the selected save.
 * Only journal a save that still belongs to the send, including when the later write failed.
 */
internal fun verifiedComposerSave(
    saved: SelectedMessageDraftContentFfi?,
    source: String,
    dictationSave: ComposerSave?,
    current: Boolean,
    attachmentsChanged: Boolean,
): SelectedMessageDraftContentFfi? {
    val selected = saved?.let { ComposerSave(it.createdAtMs, it.updatedAtMs, it.replyToMessageIdHex) }
    if (!current && (dictationSave == null || dictationSave != selected)) return null
    checkNotNull(saved) { "Missing composer save" }
    check(saved.content.trim() == source) { "Tagged composer save changed" }
    // Only the attachment generation may move without handing these words to another draft.
    if (dictationSave != null && dictationSave != selected) {
        check(attachmentsChanged && dictationSave.reply == saved.replyToMessageIdHex) {
            "Dictation source changed before admission"
        }
    }
    return saved
}
