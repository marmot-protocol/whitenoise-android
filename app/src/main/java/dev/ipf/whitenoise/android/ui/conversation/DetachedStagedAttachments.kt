package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.media.editor.InlineBodies
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.CollectionRecoveryTarget
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.state.DetachedAlbumDestination
import dev.ipf.whitenoise.android.state.StagedAttachmentSendClaim
import dev.ipf.whitenoise.android.state.StagedAttachmentSender
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.isStitchedSuccessorOf
import dev.ipf.whitenoise.android.state.rejectDetachedSend
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfState
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.inspectComposerPdf
import dev.ipf.whitenoise.android.ui.conversation.media.releaseUnadoptedStagedSources
import dev.ipf.whitenoise.android.ui.conversation.media.safeDocumentDisplayName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** What sending a closed chat's saved attachments with a dictated caption came to. */
internal enum class DetachedStagedSendOutcome {
    /** The saved draft offers no attachment to send, so the caption can go as text. */
    NO_ATTACHMENTS,

    /** One send carries the caption and every saved attachment, and its message is pending or accepted. */
    SENT,

    /** Nothing was sent or removed, and the caption returns to the draft beside the attachments. */
    REFUSED,

    /** The draft or the controller resolved to a different chat. Its composer cannot take the words. */
    REPLACED,
}

/**
 * Sends the attachments a closed chat keeps in its saved draft, for a sender that outlives the composer (#6524).
 *
 * A composer offers its attachment send only while it is shown, so a dictation that finished after the person left
 * had no send that carries attachments. This owner builds the same composer shelf without a screen, fills it from the
 * saved draft as reopening the chat would, and sends it through the composer's own send. One attachment, several, a
 * document and a reply share the composer's upload path. Even a single non-reply uses collection recovery.
 * A reply is admitted against the text its draft holds. The dictation emptied that text when it reserved the draft, so
 * the send names the text it read from the saved draft, where an open composer names what it shows.
 *
 * It refuses, sending and removing nothing, whenever the saved draft is not what the person saw when they left:
 * the composer closed over something the draft never stored, the shelf cannot show every saved attachment, a PDF
 * needs an answer about its metadata, the chat's agent target changed, a composer of the chat was shown since the
 * send began, or the attachments need more than one message. Several photos leave as a collection of one message,
 * which [collections] keeps whole. All calls belong on the main thread.
 */
internal class DetachedStagedAttachmentSends {
    /** The reads of a closed chat, or null for the ones the app makes. */
    internal var reads: DetachedChatReads? = null

    /** The collections that detached sends started, which publish every attachment with the words or nothing. */
    internal val collections = DetachedCollectionSends()

    private val leftUnstored = mutableSetOf<String>()

    // How often a composer of each chat was shown. A send that began before the latest visit cannot know its draft.
    private val visits = mutableMapOf<String, Int>()

    // Read off the main thread by a composer that restores its shelf, so the map and the ids are safe to read there.
    private val holds = ConcurrentHashMap<String, Hold>()

    /** Both first claims use the visit before addressing. An existing text token can still recover on retry. */
    fun guardClaim(request: ConversationDictationSendRequest): ConversationDictationSendRequest {
        val chat = key(request.accountRef, request.groupIdHex)
        val visit = visits[chat]
        val claim = { visits[chat] == visit && chat !in leftUnstored && request.beginDispatch() }
        return request.copy(beginDispatch = claim)
    }

    /** Forgets what an earlier visit left, because the composer of this chat is shown again. */
    fun noteComposerShown(
        accountRef: String?,
        groupIdHex: String,
    ) {
        val chat = key(accountRef ?: return, groupIdHex)
        leftUnstored -= chat
        visits[chat] = (visits[chat] ?: 0) + 1
    }

    /**
     * Records that the composer of this chat closed over something its saved draft does not hold, so the draft alone
     * can no longer be sent as the person left it.
     */
    fun noteLeftUnstored(
        accountRef: String?,
        groupIdHex: String,
    ) {
        leftUnstored += key(accountRef ?: return, groupIdHex)
    }

    /** The saved attachments a detached send of this chat holds, which a composer opened meanwhile must not offer. */
    fun ownedDraftIds(
        accountRef: String,
        groupIdHex: String,
    ): Set<String> = holds[key(accountRef, groupIdHex)]?.draftIds.orEmpty()

    /**
     * Sends [request]'s text with the attachments its chat's saved draft holds, as one Send from the open chat would.
     * The request's handover is claimed right before the first message is published, as in an open chat.
     * [targetIsCurrent] says whether the chat's agent target is still the one the dictation was addressed to.
     */
    @Suppress("ReturnCount") // Each refusal leaves before the shelf is sent.
    suspend fun send(
        appState: WhiteNoiseAppState,
        request: ConversationDictationSendRequest,
        origin: CollectionRecoveryTarget =
            CollectionRecoveryTarget(request.accountRef, request.groupIdHex, appState.attachmentCollections.admissions),
        targetIsCurrent: () -> Boolean = { true },
    ): DetachedStagedSendOutcome {
        val account = request.accountRef
        val group = request.groupIdHex
        val chat = key(account, group)
        val visit = visits[chat]
        // A composer that closed over more than its draft holds keeps the words here too, with nothing saved.
        if (holds.containsKey(chat) || chat in leftUnstored) return DetachedStagedSendOutcome.REFUSED
        val initial = appState.savedDraft(account, group)
        if (initial.redirected) return DetachedStagedSendOutcome.REPLACED
        if (initial.ids.isEmpty()) return withoutAttachments(chat, visit)
        if (holds.containsKey(chat) || !draftStandsForTheChat(appState, account, group, visit)) {
            return DetachedStagedSendOutcome.REFUSED
        }
        // Held before the next suspension, so a second dictation of this chat cannot build a second shelf.
        val hold = Hold(appState, account, group, visit).also { holds[chat] = it }
        try {
            return sendHeld(appState, request, hold, origin, targetIsCurrent)
        } finally {
            // A dispatched send releases the hold when it settles, which can be after this call was given up.
            if (!hold.dispatched) hold.release()
        }
    }

    /** Builds the shelf [hold] owns and sends it, unless the saved draft is not exactly what the shelf shows. */
    @Suppress("ReturnCount") // Each refusal leaves before the shelf is sent, and the caller cleans up after all.
    private suspend fun sendHeld(
        appState: WhiteNoiseAppState,
        request: ConversationDictationSendRequest,
        hold: Hold,
        origin: CollectionRecoveryTarget,
        targetIsCurrent: () -> Boolean,
    ): DetachedStagedSendOutcome {
        val account = request.accountRef
        val group = request.groupIdHex
        // The dictation's own emptying of the draft text may still be queued, and the draft is read as it lands.
        withTimeoutOrNull(TEXT_SAVE_WAIT_MS) { appState.composerDraftExpansionBridge.flushText(account, group) }
        val shelf = openShelf(appState, request, hold, origin)
        if (shelf == null) {
            return if (origin.redirected) DetachedStagedSendOutcome.REPLACED else DetachedStagedSendOutcome.REFUSED
        }
        val saved = appState.savedDraft(account, group)
        if (saved.redirected) return DetachedStagedSendOutcome.REPLACED
        // Attachments an earlier send still owns are not this send's to carry, the text send decides about them.
        val savedIds = saved.ids - appState.collectionOwnedDraftIds(account, group)
        if (savedIds.isEmpty() && shelf.draftIds.isEmpty()) return withoutAttachments(key(account, group), hold.visit)
        // The draft is read once more after the attachments were prepared, which takes long enough to change it.
        if (savedIds != shelf.draftIds || !shelf.everyAttachmentCanLeave()) return DetachedStagedSendOutcome.REFUSED
        val latest = appState.savedDraft(account, group)
        if (latest.redirected) return DetachedStagedSendOutcome.REPLACED
        val allCanLeave = latest.ids - appState.collectionOwnedDraftIds(account, group) == savedIds
        // Asked last, after every suspension above, during which the person may have opened the chat and left it.
        if (!allCanLeave || !draftStandsForTheChat(appState, account, group, hold.visit)) {
            return DetachedStagedSendOutcome.REFUSED
        }
        hold.draftIds = shelf.draftIds
        val known = collections.known(appState)
        val claim = { claimWhole(appState, request, hold, known, latest) }
        val reply = appState.detachedReplyDestination(request, origin, latest)
        val sender = shelf.sender(saved.text, targetIsCurrent, { hold.dispatched = true }, hold::release, reply)
        val sent = sender.sendWithCaption(request.payload, claim, request.onPendingShown)
        // Only pre-claim redirects need a notice here. An admitted upload owns its own recovery.
        reply?.redirectedBeforeClaim?.let {
            origin.follow(it)
            return DetachedStagedSendOutcome.REPLACED
        }
        return if (sent) DetachedStagedSendOutcome.SENT else DetachedStagedSendOutcome.REFUSED
    }

    /**
     * Claims [request]'s dictation for the send, as its last step before anything is published. Nothing waits between
     * the checks here and the handover, so the chat is asked once more after the send's own waits, and a send that
     * needs more than one message is refused. A collection keeps the words in memory from here on, so its owner
     * learns whose they are. [known] are the collections from before the send.
     */
    private fun claimWhole(
        appState: WhiteNoiseAppState,
        request: ConversationDictationSendRequest,
        hold: Hold,
        known: Set<String>,
        latest: SavedDraftShape,
    ): Boolean {
        val stands = draftStandsForTheChat(appState, request.accountRef, request.groupIdHex, hold.visit)
        val claimed = stands && collections.isOneMessage(appState, request, known) && request.beginDispatch()
        if (claimed) collections.claimed(appState, request, known, hold.draftIds, latest)
        return claimed
    }

    /**
     * What a saved draft without attachments comes to: the words may go as text, unless a composer of the chat was
     * shown since the send began, which may hold a pick the draft has not stored yet.
     */
    private fun withoutAttachments(
        chat: String,
        visit: Int?,
    ): DetachedStagedSendOutcome =
        if (visits[chat] == visit && chat !in leftUnstored) {
            DetachedStagedSendOutcome.NO_ATTACHMENTS
        } else {
            DetachedStagedSendOutcome.REFUSED
        }

    /**
     * Whether the saved draft alone is what the person left in this chat: no composer shows it now or was shown since
     * the send began ([visit]), none closed over more than it holds, and its account is still the active one.
     */
    private fun draftStandsForTheChat(
        appState: WhiteNoiseAppState,
        accountRef: String,
        groupIdHex: String,
        visit: Int?,
    ): Boolean =
        key(accountRef, groupIdHex) !in leftUnstored &&
            visits[key(accountRef, groupIdHex)] == visit &&
            appState.activeAccountRef == accountRef &&
            !appState.composerIsShown(accountRef, groupIdHex)

    /** Builds the chat's shelf from its saved draft, with the request's reply selected, or null when it cannot. */
    private suspend fun openShelf(
        appState: WhiteNoiseAppState,
        request: ConversationDictationSendRequest,
        hold: Hold,
        origin: CollectionRecoveryTarget,
    ): DetachedShelf? {
        val reads = appState.detachedChatReads
        val sender = reads.sender(request.accountRef, request.groupIdHex) ?: return null
        val controller = sender.controller
        try {
            val account = controller.boundAccountRef
            val group = controller.group
            if (account == request.accountRef && group.isStitchedSuccessorOf(request.groupIdHex)) {
                origin.follow(group.groupIdHex)
            }
            val sameId = group.groupIdHex.equals(request.groupIdHex, ignoreCase = true)
            val sameChat = account == request.accountRef && sameId
            val reply = request.replyToMessageIdHex?.takeIf { sameChat && it.isNotBlank() }
            val replyRecord = reply?.let { reads.reply(request.accountRef, request.groupIdHex, it) }
            if (!sameChat || (reply != null && replyRecord == null)) return null
            if (replyRecord != null) controller.replyingTo = replyRecord
            // The hold owns the shelf before it is filled, so a send given up meanwhile still deletes its copies.
            return DetachedShelf(appState, sender, request.accountRef).also {
                hold.shelf = it
                it.restore()
            }
        } finally {
            if (hold.shelf == null) controller.onCleared()
        }
    }

    private fun key(
        accountRef: String,
        groupIdHex: String,
    ) = "$accountRef|$groupIdHex"

    /** One chat's detached send, from the moment it starts reading the draft until its send is accepted or refused. */
    private inner class Hold(
        private val appState: WhiteNoiseAppState,
        private val accountRef: String,
        private val groupIdHex: String,
        /** How often a composer of the chat had been shown when the send began. */
        val visit: Int?,
    ) {
        var shelf: DetachedShelf? = null

        @Volatile var draftIds: Set<String> = emptySet()

        var dispatched = false
        private var released = false

        /** Ends the send's ownership once, and has a composer opened meanwhile read the draft again. */
        fun release() {
            if (released) return
            released = true
            holds.remove(key(accountRef, groupIdHex), this)
            shelf?.close(keepFiles = appState.composerIsShown(accountRef, groupIdHex))
            appState.retainedConversationStates.recordNativeComposerCleanup(accountRef, groupIdHex)
        }
    }
}

/**
 * One closed chat's composer shelf, restored from its saved draft and released once its send is accepted or refused.
 * The send's uploads and their retained bytes belong to the app, as after leaving an open chat during a send.
 */
private class DetachedShelf(
    private val appState: WhiteNoiseAppState,
    private val mediaSender: ConversationMediaSender,
    accountRef: String,
) {
    private val controller = mediaSender.controller
    private val context = appState.appContext
    private val media = mutableStateOf(emptyList<PendingMediaSlot>())
    private val documents = mutableStateOf(emptyList<Uri>())
    private val documentIds = mutableStateOf(emptyMap<String, String>())
    private val shareFiles = PrivateShareFiles(context)
    private val draft =
        ConversationMediaDraftState(
            appState,
            controller,
            context,
            appState.mutationsScope,
            // No photo editor opens on a shelf nobody sees, so its messages are never shown.
            PhotoEditorMessages(
                animationNotEditable = "",
                sourceNotEditable = "",
                sourceUnavailable = "",
                saveFailed = "",
                budgetExceeded = "",
            ),
        )
    private val staged =
        ConversationStagedAttachments(
            owner = StagedAttachmentOwner(appState, controller, closedChat(), mediaSender, context, detached = true),
            states =
                StagedAttachmentStates(
                    mediaSlots = media,
                    documentUris = documents,
                    documentDraftIds = documentIds,
                    mediaPreviewIndex = mutableStateOf(null),
                    stagedDocument = mutableStateOf(null),
                    importedShareFiles = shareFiles,
                    sendClaim = StagedAttachmentSendClaim(),
                    importedShareShelf =
                        ImportedShareComposerShelf(
                            media,
                            documents,
                            documentIds,
                            accountRef,
                            controller.group.groupIdHex,
                        ),
                    importedShareAccount =
                        appState.accounts
                            .firstOrNull { it.label == accountRef }
                            ?.accountIdHex
                            .orEmpty(),
                    activeMediaDraft = AtomicReference(draft),
                ),
            mediaDraftState = draft,
            onAfterSend = {},
        )
    private var shown = emptyList<MessageDraftAttachmentFfi>()

    /** The saved attachments this shelf shows, by their draft ids. */
    val draftIds: Set<String> get() = shown.mapTo(HashSet()) { it.id }

    /** Fills the shelf from the saved draft and reads its PDFs, as the composer does when its chat opens. */
    suspend fun restore() {
        draft.restoreComposerAttachments(controller, media, documents, documentIds, shareFiles)
        val photos =
            media.value.mapNotNull { slot ->
                draft.preparedPhotos[slot.id]?.attachment ?: draft.backedPhotos[slot.id]?.attachment
            }
        shown = photos + documents.value.mapNotNull { draft.preparedDocuments[it]?.attachment }
        val choices = mediaSender.pdfChoices
        documents.value.forEach(choices::reading)
        documents.value.forEach { uri ->
            val document = draft.preparedDocuments[uri]
            val name = document?.attachment?.fileName ?: uri.lastPathSegment
            val metadata = inspectComposerPdf(context, uri, name, document, choices.storedPdf)
            choices.record(uri, ComposerPdfState(safeDocumentDisplayName(name), metadata, document))
        }
    }

    /**
     * Whether each attachment comes through the preparation its send runs again. Several attachments leave as a
     * collection, which skips one that fails there and publishes the rest with the words, and nobody is here to see
     * that. A single message, which a reply always is, leaves whole or not at all.
     */
    suspend fun everyAttachmentCanLeave(): Boolean {
        if (controller.replyingTo != null || media.value.size + documents.value.size < 2) return true
        val photos = draft.preparedAttachments()
        val files = draft.preparedDocumentAttachments()
        val copies = mutableListOf<StagedUploadSource>()
        val staging = FileBackedSendStaging { copies += it }
        try {
            val photosLeave =
                media.value.all { slot ->
                    val own = photos.filterKeys { it == slot.id }
                    mediaSender
                        .prepareStagedAttachments(listOf(slot), emptyList(), own, emptyMap(), true, staging)
                        .images.size == 1
                }
            return photosLeave &&
                documents.value.all { uri ->
                    val own = files.filterKeys { it == uri }
                    mediaSender
                        .prepareStagedAttachments(emptyList(), listOf(uri), emptyMap(), own, true, staging)
                        .documents.attachments.size == 1
                }
        } finally {
            withContext(NonCancellable) { releaseUnadoptedStagedSources(copies, emptySet()) }
        }
    }

    /**
     * The composer's own attachment send over this shelf. [savedText] is the text the saved draft held when the
     * shelf was filled, which a reply's admission compares with the draft again. Nobody can answer a question here,
     * so a send that stops to ask whether a PDF keeps its metadata is refused, as it is when its composer closes.
     * A send whose chat changed its agent target since the dictation was addressed is refused in the step that
     * captures the route, and again wherever the send checks its route ([targetIsCurrent]).
     * [onDispatched] runs when the send starts and [onSettled] once it is accepted or refused.
     */
    fun sender(
        savedText: String,
        targetIsCurrent: () -> Boolean,
        onDispatched: () -> Unit,
        onSettled: () -> Unit,
        reply: DetachedAlbumDestination?,
    ): StagedAttachmentSender =
        StagedAttachmentSender(
            hasStaged = { media.value.isNotEmpty() || documents.value.isNotEmpty() },
            isBusy = {
                val isReply = controller.replyingTo != null
                staged.sendClaim.isHeld || draft.blocksSend(media.value, documents.value, isReply = isReply)
            },
            dispatch = { caption, handover, onResult ->
                handover.detachedReply = reply
                onDispatched()
                val settle = { accepted: Boolean ->
                    onSettled()
                    onResult(accepted)
                }
                if (targetIsCurrent()) {
                    val prompt = ComposerAgentPrompt(caption, targetIsCurrent, draftText = savedText)
                    staged.confirmAndSend(prompt, settle, handover = handover, announceRefusal = false)
                    mediaSender.pdfChoices.cancel(asRefusal = true)
                } else {
                    settle(false)
                }
            },
        )

    /**
     * Retires the shelf's controller, keeping the saved draft, any send under way and the bytes failed sends keep for
     * Retry. Its plaintext copies are deleted unless a composer of this chat is shown, which may show the same files
     * and cleans up when it closes ([keepFiles]).
     */
    fun close(keepFiles: Boolean) {
        if (!keepFiles) {
            shown.forEach { runCatching { draftPresentationFile(context, it, createDirectory = false)?.delete() } }
        }
        controller.onCleared()
    }

    /** The chat as the shelf's owner names it, which only a shown composer reads further. */
    private fun closedChat() =
        ChatListItem(
            group = controller.group,
            latest = null,
            otherMemberAccount = null,
            memberCount = 0,
            memberSnapshot = null,
        )
}

/**
 * Sends a detached dictation with the attachments its chat's saved draft holds. Null means the draft offers none, so
 * the caller goes on to send the text alone. A refusal gives the reserved draft back and reports false.
 * [targetIsCurrent] says whether the chat's agent target is still the one the dictation was addressed to.
 */
internal suspend fun WhiteNoiseAppState.sendDetachedAttachments(
    request: ConversationDictationSendRequest,
    origin: CollectionRecoveryTarget,
    targetIsCurrent: () -> Boolean,
): Boolean? =
    when (detachedStagedSends.send(this, request, origin, targetIsCurrent)) {
        DetachedStagedSendOutcome.NO_ATTACHMENTS -> null
        DetachedStagedSendOutcome.SENT -> true
        DetachedStagedSendOutcome.REFUSED -> request.rejectDetachedSend()
        DetachedStagedSendOutcome.REPLACED -> {
            // Take ownership before Paste or the handoff timeout can reclaim the words. The conversation
            // verifies a successor before redirecting a notice that still belongs to the original id.
            if (request.takeForNotice()) {
                attachmentCollections.retiredDictations.keepSeparate(origin, request.recoveryText)
            }
            false
        }
    }

/**
 * Tells detached sends that this composer is shown, and returns what to run when it closes: the note that it closed
 * over a pick still being prepared, a drop still importing, a PDF set to keep its metadata or a send of its own,
 * none of which the saved draft can stand for.
 */
internal fun ConversationStagedAttachments.shownToDetachedSends(
    imageDropImport: ComposerImageDropImport,
    newest: () -> ConversationStagedAttachments,
): () -> Unit {
    val sends = owner.appState.detachedStagedSends
    val account = owner.controller.boundAccountRef
    val group = owner.controller.group.groupIdHex
    sends.noteComposerShown(account, group)
    return { if (newest().holdsMoreThanItsDraft(imageDropImport)) sends.noteLeftUnstored(account, group) }
}

/**
 * Notes the shared-in attachments [exiting] a closing composer takes off its shelf. [keptIn] is the draft state that
 * keeps their saved copies, or null when they are released with the shelf. Either way a later detached send must not
 * leave without one the person saw, so only attachments that are all stored and kept leave the chat sendable. A PDF
 * the person set to keep its metadata ([keepsPdfMetadata]) does not, because the saved draft does not record that.
 */
internal fun WhiteNoiseAppState.noteSharesLeavingShelf(
    accountRef: String?,
    groupIdHex: String,
    exiting: RestoredConversationAttachments,
    keptIn: ConversationMediaDraftState?,
    keepsPdfMetadata: (Uri) -> Boolean = { false },
) {
    if (exiting.mediaSlots.isEmpty() && exiting.documentUris.isEmpty()) return
    val allKept =
        keptIn != null &&
            exiting.mediaSlots.all { it.id in keptIn.preparedPhotos || it.id in keptIn.backedPhotos } &&
            exiting.documentUris.all { it in keptIn.preparedDocuments && !keepsPdfMetadata(it) }
    if (!allKept) detachedStagedSends.noteLeftUnstored(accountRef, groupIdHex)
}

/** Whether this shelf shows or sends something the saved draft does not hold exactly as shown. */
private fun ConversationStagedAttachments.holdsMoreThanItsDraft(imageDropImport: ComposerImageDropImport): Boolean {
    val draft = mediaDraftState
    val unstoredPhoto = pendingMediaSlots.any { it.id !in draft.preparedPhotos && it.id !in draft.backedPhotos }
    val unstoredDocument = pendingDocumentUris.any { it !in draft.preparedDocuments }
    val keptMetadata = pendingDocumentUris.any(owner.mediaSender.pdfChoices::keepsOriginal)
    return imageDropImport.isImporting || sendClaim.isHeld || unstoredPhoto || unstoredDocument || keptMetadata
}

/** What a saved draft holds, as far as a detached send compares it: its attachments' ids and its text. */
internal class SavedDraftShape(
    val ids: Set<String>,
    val text: String,
    val redirected: Boolean = false,
    val revision: MessageDraftRevisionFfi? = null,
    val selection: SelectedMessageDraftContentFfi? = null,
    val reply: String? = null,
)

/** Distinguish a missing attachment from an unreadable draft during recovery. */
internal suspend fun WhiteNoiseAppState.readSavedDraft(
    accountRef: String,
    groupIdHex: String,
): SavedDraftShape? {
    val read = messageDraftRepository.files.revisioned(accountRef, groupIdHex, InlineBodies.None).getOrNull()
    return read?.let {
        val draft = it.draft
        SavedDraftShape(
            draft?.mediaAttachments.orEmpty().mapTo(HashSet()) { row -> row.id },
            draft?.content.orEmpty(),
            revision = it.revision,
            selection = it.selection,
            reply = draft?.replyToMessageIdHex,
            redirected = draft != null && !draft.groupIdHex.equals(groupIdHex, ignoreCase = true),
        )
    }
}

/** Admission treats an unread draft as empty and refuses to claim the attachments. */
private suspend fun WhiteNoiseAppState.savedDraft(
    accountRef: String,
    groupIdHex: String,
): SavedDraftShape = readSavedDraft(accountRef, groupIdHex) ?: SavedDraftShape(emptySet(), "")

/** Whether a composer of this chat is on screen, which then owns the shelf and its send. */
private fun WhiteNoiseAppState.composerIsShown(
    accountRef: String,
    groupIdHex: String,
): Boolean = conversationControllers.newestMatching(accountRef, groupIdHex) != null

/** How long a detached send waits for the draft's queued text save before it reads the draft as it is. */
private const val TEXT_SAVE_WAIT_MS = 1_000L

private val detachedSends = WeakHashMap<WhiteNoiseAppState, DetachedStagedAttachmentSends>()

/** This app state's sender for the saved attachments of closed chats, which holds the state only during a send. */
internal val WhiteNoiseAppState.detachedStagedSends: DetachedStagedAttachmentSends
    get() = synchronized(detachedSends) { detachedSends.getOrPut(this) { DetachedStagedAttachmentSends() } }
