package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.audio.publishDraftRevision
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionRecoveryTarget
import dev.ipf.whitenoise.android.state.DetachedAlbumDestination
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.isStitchedSuccessorOf
import dev.ipf.whitenoise.android.ui.conversation.media.releaseUnadoptedStagedSources
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps a collection that a detached dictation started whole (#6524): every attachment is published with the words,
 * or nothing is. Offer the words separately if the original draft no longer owns the attachments.
 *
 * A collection takes its words when it is journaled and holds them in memory. When it is dropped before MDK accepts
 * the message that carries them, after an account switch or a cancel, it trusts the composer's draft to still hold
 * them. A dictation emptied that draft when it reserved it, so this owner puts the words back and says "Not sent".
 * The words go back as dictated, never as the translation that was made for this send. A chat or an account that
 * was removed meanwhile, by Leave and Delete, sign-out or a wipe, gets no words or notice ([restoreUnsentWords]).
 * It also drops a collection whose own preparation loses a file before anything is published or queued ([givesUp]).
 * An open chat skips such a file and sends the rest, which nobody is there to see after a detached send.
 * A detached claim requires a single message with known sizes ([isOneMessage]). An overflow during preparation
 * also refuses the whole send. Only the original chat with the same attachments can reclaim the words.
 * The words live in memory, so a process that ends before the message is accepted still loses them, as it does for
 * a dictation sent from an open chat. All calls belong on the main thread.
 */
internal class DetachedCollectionSends {
    private val words = mutableMapOf<String, String>()

    /** Whether a collection is still followed, until its words are sent or back in the draft. */
    val isFollowing: Boolean get() = words.isNotEmpty()

    /** The collections that exist before a send starts, so [claimed] can tell which one the send added. */
    fun known(appState: WhiteNoiseAppState): Set<String> {
        val registry = appState.attachmentCollections
        return registry.operations.value.keys
    }

    /**
     * Whether [request]'s send leaves as one message: on its own, or as a collection that needs no second message.
     * Asked right before the send claims the dictation, while nothing is published. The words go with the first
     * message, and a later one that lost a file could no longer take them back, so such a send is refused whole.
     * Estimated sizes cannot prove a fit. Leave early photos with their original draft before taking ownership.
     */
    fun isOneMessage(
        appState: WhiteNoiseAppState,
        request: ConversationDictationSendRequest,
        known: Set<String>,
    ): Boolean {
        val operation = added(appState, request, known) ?: return true
        return !operation.sentEarly && operation.chunks.size == 1 && operation.liveCaption != null
    }

    /**
     * Notes the collection that [request]'s send journaled, if it left as one, and follows it until MDK accepts the
     * message with the words. Called as the send claims the dictation. [known] are the collections that existed
     * before the send and [draftIds] the saved attachments it carries.
     */
    fun claimed(
        appState: WhiteNoiseAppState,
        request: ConversationDictationSendRequest,
        known: Set<String>,
        draftIds: Set<String>,
        latest: SavedDraftShape,
    ) {
        val added = added(appState, request, known) ?: return
        val account = added.accountRef
        val group = added.groupIdHex
        checkNotNull(added.liveCaption).destination =
            DetachedAlbumDestination(group, latest.revision, latest.text, latest.reply) {
                appState.detachedChatReads.group(account, group)
            }
        words[added.id] = request.recoveryText
        val fence = appState.attachmentCollections.admissions
        val target = CollectionRecoveryTarget(added.accountRef, added.groupIdHex, fence)
        appState.launchMutation { returnWordsUnlessSent(appState, added, draftIds, target) }
    }

    /** The collection that [request]'s send journaled since [known] was read, or null when it journaled none. */
    private fun added(
        appState: WhiteNoiseAppState,
        request: ConversationDictationSendRequest,
        known: Set<String>,
    ): AttachmentCollectionOperation? {
        val registry = appState.attachmentCollections
        val live = registry.operations.value.values
        return live.firstOrNull {
            it.id !in known && it.accountRef == request.accountRef && it.groupIdHex == request.groupIdHex
        }
    }

    /**
     * Returns a detached send to its draft if preparation skipped a file, ran out of workers or split the album.
     * Once a message has been queued, only its normal send outcome may release the draft.
     */
    suspend fun givesUp(
        appState: WhiteNoiseAppState,
        operation: AttachmentCollectionOperation,
        prepared: PreparedChunk,
    ): Boolean {
        val incomplete = prepared.skipped.isNotEmpty() || prepared.saturated || prepared.overflow != null
        if (!incomplete || !releaseUnqueued(appState, operation)) return false
        releaseUnadoptedStagedSources(prepared.staged, emptySet())
        return true
    }

    /** A refused first row has no bubble to retry. Let the draft own the whole detached send again. */
    fun releaseUnqueued(
        appState: WhiteNoiseAppState,
        operation: AttachmentCollectionOperation,
    ): Boolean {
        val live = appState.attachmentCollections.operations.value[operation.id]
        val untouched = live != null && live.ownedByComposerDraft && live.chunks.none { it.clientToken != null }
        if (operation.id !in words || !untouched) return false
        appState.discardReconciledComposerCollection(operation)
        return true
    }

    /**
     * Waits until [operation] is gone or MDK accepted its words, and puts the words back unless they were sent or
     * their chat was removed since the send captured [target]. The collection is followed until that is decided.
     */
    private suspend fun returnWordsUnlessSent(
        appState: WhiteNoiseAppState,
        operation: AttachmentCollectionOperation,
        draftIds: Set<String>,
        target: CollectionRecoveryTarget,
    ) {
        var sent = false
        val registry = appState.attachmentCollections
        registry.operations
            .map { it[operation.id] }
            .first { live ->
                sent = sent || live?.wordsAreSent == true
                live == null || sent
            }
        val text = words[operation.id] ?: return
        try {
            if (!sent && operation.liveCaption?.accepted != true) appState.restoreUnsentWords(target, draftIds, text)
        } finally {
            words.remove(operation.id)
        }
    }
}

/**
 * A sign-out or wipe must finish first. A failed read keeps the words in memory until the draft
 * and its destination can be verified or any chat in the upgrade chain has been removed.
 */
private suspend fun WhiteNoiseAppState.restoreUnsentWords(
    target: CollectionRecoveryTarget,
    draftIds: Set<String>,
    text: String,
) {
    val teardown = accountSession.teardownSuppression
    val changes = attachmentCollections.admissions.removalRevision
    val locked = { appLock.screenVisible || appLock.evaluationPending }
    val canRecover = { !target.removed && !teardown.isSuppressed(target.account) && !locked() }
    var retryMs = INITIAL_DRAFT_RETRY_MS
    while (!target.removed) {
        teardown.awaitEnded(target.account)
        if (locked()) {
            combine(snapshotFlow(locked), changes) { blocked, _ -> !blocked || target.removed }.first { it }
        } else if (canRecover()) {
            if (tryRestoreWords(target, draftIds, text, canRecover)) return
            if (canRecover()) {
                withTimeoutOrNull(retryMs) { changes.first { target.removed } }
                retryMs = (retryMs * 2).coerceAtMost(MAX_DRAFT_RETRY_MS)
            }
        }
    }
}

/**
 * Read retirement last since an upgrade can complete during the draft read. The successor may
 * inherit the attachments but its draft belongs to that chat. False requests a fresh attempt.
 */
private suspend fun WhiteNoiseAppState.tryRestoreWords(
    target: CollectionRecoveryTarget,
    draftIds: Set<String>,
    text: String,
    canRecover: () -> Boolean,
): Boolean {
    val account = target.account
    val group = target.group
    val drafts = messageDraftRepository.coordinated
    val generation = drafts.generation(account, group)
    val current = { canRecover() && drafts.isCurrent(account, group, generation) }
    // An explicit clear and a cold cache both look empty until the writer finishes.
    composerDraftExpansionBridge.flushText(account, group)
    val draft = if (current()) readSavedDraft(account, group) else null
    if (draft == null || !current()) return false
    val resolved = detachedChatReads.group(account, group)
    val successor = resolved?.takeIf { it.isStitchedSuccessorOf(group) }
    return when {
        !current() -> false
        successor != null || draft.redirected || !draft.ids.containsAll(draftIds) -> {
            if (successor != null) target.follow(successor.groupIdHex)
            attachmentCollections.retiredDictations.keepSeparate(target, text)
            true
        }
        else -> finishRecovery(target, text, draft.text, resolved?.isRetired, generation)
    }
}

/** Commit without another suspension so the verified generation still owns the editor. */
private fun WhiteNoiseAppState.finishRecovery(
    target: CollectionRecoveryTarget,
    text: String,
    savedText: String,
    retired: Boolean?,
    generation: MessageDraftGeneration,
): Boolean =
    when (attachmentCollections.retiredDictations.recover(target, text, retired)) {
        null -> false
        true -> true
        false -> returnDetachedWords(target.account, target.group, text, savedText, generation)
    }

/** Whether MDK accepted the message of this collection that carries its words. */
private val AttachmentCollectionOperation.wordsAreSent: Boolean
    get() = chunks.any { it.carriesCaption && it.state == CollectionChunkState.ACCEPTED }

/**
 * Puts [text] back into this chat's draft, ahead of anything typed there since, and says that it was not sent. An
 * open composer of the chat reloads the draft, and a write of the editor it shows before can no longer replace it.
 * A draft that already starts with the words as this puts them back is left alone, with no notice. Words that only
 * appear inside newer typing, "go" in "ongoing", are put back all the same.
 */
private fun WhiteNoiseAppState.returnDetachedWords(
    accountRef: String,
    groupIdHex: String,
    text: String,
    savedText: String,
    generation: MessageDraftGeneration,
): Boolean {
    // A failed clear also leaves stale text in storage. Use the same read guard as opening the composer.
    var fallback = ""
    draftWriter.runHydrationIfCurrent(accountRef, groupIdHex, generation) { fallback = savedText }
    val current = draftStore.get(accountRef, groupIdHex) ?: fallback
    if (current == text || current.startsWith("$text\n")) return true
    val restored = if (current.isBlank()) text else "$text\n$current"
    val value = TextFieldValue(restored, TextRange(restored.length))
    val claimed = composerDraftExpansionBridge.setDraftIfCurrent(accountRef, groupIdHex, generation.value, value)
    if (claimed) {
        shortcutSwitchWarmCache.invalidate(accountRef)
        conversationDictation.publishDraftRevision(accountRef, groupIdHex)
        dictation.presentNotSent()
    }
    return claimed
}

/**
 * Whether [prepared] failed to hold the whole detached message. Leave ordinary collections to their own rules.
 */
internal suspend fun WhiteNoiseAppState.dropsDetachedCollection(
    operation: AttachmentCollectionOperation,
    prepared: PreparedChunk,
): Boolean = detachedStagedSends.collections.givesUp(this, operation, prepared)

internal const val INITIAL_DRAFT_RETRY_MS = 250L
internal const val MAX_DRAFT_RETRY_MS = 30_000L
