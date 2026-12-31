package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.audio.publishDraftRevision
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import dev.ipf.whitenoise.android.media.editor.withDraftLock
import dev.ipf.whitenoise.android.state.CollectionRecoveryTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DetachedAlbumDestination
import dev.ipf.whitenoise.android.state.DetachedReplyRecovery
import dev.ipf.whitenoise.android.state.RefusedReply
import dev.ipf.whitenoise.android.state.RetiredCollectionDictation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.isStitchedSuccessorOf
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.validRawMessage
import kotlinx.coroutines.delay

/** What a detached send reads about the chat it has no screen for. Tests can replace the native reads. */
internal class DetachedChatReads(
    /** Opens the chat's media sender, or null when the chat cannot be read. */
    val sender: suspend (accountRef: String, groupIdHex: String) -> ConversationMediaSender?,
    /** Reads the latest group after a send fails, without relying on a mounted timeline. */
    val group: suspend (accountRef: String, groupIdHex: String) -> AppGroupRecordFfi?,
    /** Reads the stored message a reply answers, or null when it is not there. */
    val reply: suspend (accountRef: String, groupIdHex: String, messageIdHex: String) -> AppMessageRecordFfi?,
)

/**
 * A detached reply has no collection to recover its transcript. Keep the original revision even when
 * staging the reply cannot supply a consuming revision, and return only the untranslated words on refusal.
 */
internal fun WhiteNoiseAppState.detachedReplyDestination(
    request: ConversationDictationSendRequest,
    origin: CollectionRecoveryTarget,
    saved: SavedDraftShape,
): DetachedAlbumDestination? {
    if (request.replyToMessageIdHex.isNullOrBlank()) return null
    val account = request.accountRef
    val group = request.groupIdHex
    val generation = composerDraftGeneration(account, group)
    val prior = request.expectedDraftText
    val recovery =
        DetachedReplyRecovery(
            attachmentCollections.retiredDictations,
            origin,
            request.recoveryText,
            saved.selection,
        ) { reserved ->
            if (prior.isNotEmpty() && saved.text.isEmpty()) {
                launchMutation { restoreReservedReplyDraft(origin, prior, generation, reserved) }
            }
        }
    return DetachedAlbumDestination(
        group,
        saved.revision,
        saved.text,
        saved.reply,
        recovery,
        resolve = { detachedChatReads.group(account, group) },
    )
}

/** An unconfirmed retirement stays private while Retry owns the failed send. A newer attempt revokes this read. */
internal suspend fun WhiteNoiseAppState.checkRefusedReply(refusal: RefusedReply) {
    val notices = attachmentCollections.retiredDictations
    val account = refusal.account
    val group = refusal.group

    fun current() =
        activeAccountRef == account &&
            !appLock.screenVisible &&
            !appLock.evaluationPending &&
            refusal in notices.refused.value &&
            !refusal.recovery.target.removed

    var retryMs = INITIAL_DRAFT_RETRY_MS
    while (current()) {
        accountSession.teardownSuppression.awaitEnded(account)
        if (!current()) return
        val record = detachedChatReads.group(account, group)
        if (record != null) {
            val successor = record.groupIdHex.takeIf { record.isStitchedSuccessorOf(group) }
            if (current() && (record.isRetired || successor != null)) notices.confirmRetirement(refusal, successor)
            return
        }
        delay(retryMs)
        retryMs = (retryMs * 2).coerceAtMost(MAX_DRAFT_RETRY_MS)
    }
}

private const val PREFIX_RESTORE_ATTEMPTS = 3

/** MDK may have carried the exact reserved shelf to a joined chat. Never replay an unconditional text write. */
private suspend fun WhiteNoiseAppState.restoreReservedReplyDraft(
    origin: CollectionRecoveryTarget,
    text: String,
    generation: Long,
    reserved: SelectedMessageDraftContentFfi,
) {
    val account = origin.account
    val original = reserved.groupIdHex

    fun current() =
        !origin.removed &&
            !accountSession.teardownSuppression.isSuppressed(account) &&
            composerDraftGeneration(account, original) == generation

    repeat(PREFIX_RESTORE_ATTEMPTS) { attempt ->
        if (attempt > 0) delay(INITIAL_DRAFT_RETRY_MS)
        if (!current()) return
        if (runCatchingCancellable { restoreCarriedPrefix(account, text, reserved, ::current) }.isSuccess) return
    }
}

/** Only MDK's resolution of the original id may name a replacement. A concurrent move fails the revision check. */
private suspend fun WhiteNoiseAppState.restoreCarriedPrefix(
    account: String,
    text: String,
    reserved: SelectedMessageDraftContentFfi,
    current: () -> Boolean,
) {
    val selected = marmotIo { selectedMessageDraft(account, reserved.groupIdHex) }
    val destination = selected.draft?.groupIdHex ?: return
    val stamp = draftWriter.generation(account, destination)
    val sameShelf = selected.draft == reserved.copy(groupIdHex = destination)
    if (!sameShelf || !canReturnPrefix(account, reserved.groupIdHex, destination)) return
    messageDraftRepository.withDraftLock(account, destination) {
        if (!current() || draftWriter.generation(account, destination) != stamp) return@withDraftLock
        if (!draftStore.get(account, destination).isNullOrEmpty()) return@withDraftLock
        marmotIo {
            val reply = reserved.replyToMessageIdHex
            saveMessageDraftInputsIfRevision(account, selected.revision, text, reply, emptyList())
        }
        if (current()) {
            draftWriter.runHydrationIfCurrent(account, destination, stamp) {
                draftStore.set(account, destination, TextFieldValue(text, TextRange(text.length)))
            }
            shortcutSwitchWarmCache.invalidate(account)
            conversationDictation.publishDraftRevision(account, destination)
        }
    }
}

/** The successor had no composer when the original reserved its draft. Even a queued clear is a newer choice. */
private fun WhiteNoiseAppState.canReturnPrefix(
    account: String,
    original: String,
    destination: String,
): Boolean =
    destination == original ||
        messageDraftRepository.coordinated.isTextCurrent(account, destination, MessageDraftGeneration(0L))

/** A direct open of the replacement can miss the chat list's earlier upgrade event. */
internal suspend fun WhiteNoiseAppState.followRetiredDictation(entry: RetiredCollectionDictation) {
    val notices = attachmentCollections.retiredDictations
    val unlocked = { !appLock.screenVisible && !appLock.evaluationPending }
    val current = { activeAccountRef == entry.account && unlocked() && entry in notices.words.value }
    var retryMs = INITIAL_DRAFT_RETRY_MS
    while (current()) {
        accountSession.teardownSuppression.awaitEnded(entry.account)
        if (!current()) return
        val record = detachedChatReads.group(entry.account, entry.group)
        if (record != null) {
            if (current() && record.isStitchedSuccessorOf(entry.group)) notices.redirect(entry, record.groupIdHex)
            return
        }
        delay(retryMs)
        retryMs = (retryMs * 2).coerceAtMost(MAX_DRAFT_RETRY_MS)
    }
}

/** The message a detached reply answers, read from the chat's stored messages, or null when it is not there. */
private suspend fun WhiteNoiseAppState.detachedReply(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
): AppMessageRecordFfi? =
    runCatchingCancellable {
        marmotIo { messages(accountRef, groupIdHex, null, null).validRawMessage(messageIdHex) }
    }.getOrNull()

/** A closed chat can change between handing off the caption and recovering it. */
internal val WhiteNoiseAppState.detachedChatReads: DetachedChatReads
    get() = detachedStagedSends.reads ?: DetachedChatReads(::openDetachedMediaSender, ::detachedGroup, ::detachedReply)

/** Reads the stored group for the original account. A failed read leaves retirement unknown. */
private suspend fun WhiteNoiseAppState.detachedGroup(
    accountRef: String,
    groupIdHex: String,
): AppGroupRecordFfi? = runCatchingCancellable { marmotIo { groupDetails(accountRef, groupIdHex).group } }.getOrNull()

/**
 * A media sender for a chat with no screen: its controller is bound to the chat's stored group and reads the member
 * list once, which addressing an agent needs, and is never started, so it opens no timeline.
 */
private suspend fun WhiteNoiseAppState.openDetachedMediaSender(
    accountRef: String,
    groupIdHex: String,
): ConversationMediaSender? {
    val group = detachedGroup(accountRef, groupIdHex)
    return group?.let {
        val controller = ConversationController(appState = this, initialGroup = it, accountRefOverride = accountRef)
        var membersRead = false
        try {
            controller.retryMembers()
            membersRead = true
        } finally {
            // A send given up while the members are read never reaches the shelf that would clear its controller.
            if (!membersRead) controller.onCleared()
        }
        ConversationMediaSender(this, controller, appContext) {}
    }
}
