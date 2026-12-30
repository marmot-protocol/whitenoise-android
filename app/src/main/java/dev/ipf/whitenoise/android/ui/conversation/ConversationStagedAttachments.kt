package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.exceedsOutgoingMessageLimit
import dev.ipf.whitenoise.android.share.ImportedShareShelf
import dev.ipf.whitenoise.android.share.ImportedShareShelfProjection
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.StagedAttachmentSendClaim
import dev.ipf.whitenoise.android.state.StagedAttachmentSender
import dev.ipf.whitenoise.android.state.StagedSendHandover
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureAgentPromptRoute
import dev.ipf.whitenoise.android.state.consumeInboundShareStreamsCapped
import dev.ipf.whitenoise.android.state.sendAgentAddressedCaption
import dev.ipf.whitenoise.android.state.tappedDraft
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerDocumentReader
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerDocumentSelection
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlotListSaver
import dev.ipf.whitenoise.android.ui.conversation.media.UriListSaver
import dev.ipf.whitenoise.android.ui.conversation.media.consentMatchesPreparedDocuments
import dev.ipf.whitenoise.android.ui.conversation.media.newPendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.removeAcceptedDocumentOccurrences
import java.util.concurrent.atomic.AtomicReference

// One combined limit for every composer intake path, media and documents together (#2576). Sends are
// split into bounded chunks, so the count no longer bounds a single message's payload.
// A reply is still one message, so ConversationMediaSender keeps it to ATTACHMENT_CHUNK_MAX_ITEMS.
internal const val MEDIA_PICKER_MAX_ITEMS = dev.ipf.whitenoise.android.state.ATTACHMENT_COLLECTION_MAX_ITEMS

/** Carries the pre-transform composer caption, captured route guard, late-draft cleanup ownership and handover. */
internal data class StagedSendAdmission(
    val draftCaption: String? = null,
    val canQueue: () -> Boolean = { true },
    val canClearLateDraft: () -> Boolean = { true },
    val handover: StagedSendHandover = StagedSendHandover(),
    /** The person edited this caption to go out as it is, so its ends are not trimmed. */
    val exactCaption: Boolean = false,
    /** The draft as Send was tapped, or null for a send that starts without waiting. */
    val tappedDraft: DraftSendClearToken? = null,
) {
    /** What this send publishes for [caption]. */
    fun publishedCaption(caption: String): String = if (exactCaption) caption else caption.trim()
}

/** What a conversation's staged attachments need from the screen that hosts them. */
internal data class StagedAttachmentOwner(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
    val chat: ChatListItem,
    val mediaSender: ConversationMediaSender,
    val context: Context,
)

/** The saveable and remembered state behind one conversation's staged attachments. */
internal data class StagedAttachmentStates(
    val mediaSlots: MutableState<List<PendingMediaSlot>>,
    val documentUris: MutableState<List<Uri>>,
    val documentDraftIds: MutableState<Map<String, String>>,
    val mediaPreviewIndex: MutableState<Int?>,
    val stagedDocument: MutableState<ComposerDocumentSelection?>,
    val importedShareFiles: PrivateShareFiles,
    val sendClaim: StagedAttachmentSendClaim,
    val importedShareShelf: ImportedShareComposerShelf,
    val importedShareAccount: String,
    val activeMediaDraft: AtomicReference<ConversationMediaDraftState?>,
)

/**
 * Owns the media and documents staged in one conversation's composer: picker admission, the imported-share
 * shelf, the shared send claim and the send that carries them with a caption.
 *
 * A new instance is built every composition over the same remembered state objects, so its callbacks always
 * see the latest owner inputs.
 */
internal class ConversationStagedAttachments(
    internal val owner: StagedAttachmentOwner,
    private val states: StagedAttachmentStates,
    /** Retained prepared shelf for this conversation; its UI is rendered only on the conversation screen. */
    val mediaDraftState: ConversationMediaDraftState,
    private val onAfterSend: () -> Unit,
) {
    val mediaSlotsState = states.mediaSlots
    val documentUrisState = states.documentUris
    val documentDraftIdsState = states.documentDraftIds
    val mediaPreviewIndexState = states.mediaPreviewIndex
    val stagedDocumentState = states.stagedDocument
    val importedShareFiles = states.importedShareFiles
    val importedShareShelf = states.importedShareShelf
    val importedShareAccount = states.importedShareAccount

    /** Keyboard Send and dictation Send share this one claim, so only the first send captures the shelf. */
    val sendClaim = states.sendClaim

    var pendingMediaSlots by states.mediaSlots
    var pendingDocumentUris by states.documentUris
    var documentDraftIds by states.documentDraftIds
    var mediaPreviewIndex by states.mediaPreviewIndex
    var stagedDocument by states.stagedDocument

    /** Admits picker photos and videos behind the shelf's limit, giving each occurrence its own slot. */
    fun admitPickedMedia(uris: List<Uri>) {
        val admission =
            admitComposerAttachments(uris, pendingMediaSlots.size, pendingDocumentUris.size, MEDIA_PICKER_MAX_ITEMS)
        pendingMediaSlots = pendingMediaSlots + admission.accepted.map(::newPendingMediaSlot)
        owner.appState.presentAdmission(owner.context, admission)
    }

    /** Admits one camera capture and reports whether the shelf kept it. */
    fun admitCapturedPhoto(captured: Uri): Boolean {
        val admission =
            admitComposerAttachments(
                listOf(captured),
                pendingMediaSlots.size,
                pendingDocumentUris.size,
                MEDIA_PICKER_MAX_ITEMS,
            )
        pendingMediaSlots = pendingMediaSlots + admission.accepted.map(::newPendingMediaSlot)
        return admission.accepted.isNotEmpty()
    }

    /** Admits picked documents behind the shelf's limit, counting every occurrence. */
    fun admitPickedDocuments(uris: List<Uri>) {
        val admission =
            admitComposerAttachments(uris, pendingMediaSlots.size, pendingDocumentUris.size, MEDIA_PICKER_MAX_ITEMS)
        documentDraftIds = newPickerDocumentIds(documentDraftIds, pendingDocumentUris, admission.accepted)
        pendingDocumentUris = pendingDocumentUris + admission.accepted
        owner.appState.presentAdmission(owner.context, admission)
    }

    /** Releases the shelf's owned private-share items when the conversation closes. */
    fun onExit() {
        states.importedShareShelf.exit(
            owner.appState,
            states.importedShareFiles,
            states.importedShareAccount,
            states.activeMediaDraft.get(),
            states.sendClaim.isHeld,
        )
    }

    /**
     * Sends the staged attachments with [caption] as one message, reporting acceptance through [onResult].
     *
     * The send is claimed once here, before the shelf is captured, so a keyboard Send and a dictation Send
     * that overlap cannot both queue the same attachments. A refused send reports false and leaves the
     * earlier send's claim alone. [onCaptionSettled] retains independent caption ownership when a
     * rejected attempt is later accepted through its failed bubble's Retry action.
     */
    @Suppress("LongParameterList") // Caption, callbacks, PDF consent, and admission share one claim.
    fun sendWithCaption(
        caption: String,
        onResult: (Boolean) -> Unit,
        onCaptionSettled: () -> Boolean = { true },
        keepPdfMetadata: Set<Uri>,
        admission: StagedSendAdmission = StagedSendAdmission(draftCaption = caption),
        onShown: () -> Unit = {},
    ) {
        states.sendClaim.send(
            onResult = onResult,
            canStart = { canStartSend(admission.publishedCaption(caption)) },
        ) { onAccepted, onRejected ->
            // Clear synchronously: a refused send may release its claim before a snapshot observer runs.
            stagedDocument = null
            val sendingMedia = pendingMediaSlots
            val sendingDocuments = pendingDocumentUris
            val unprepared = mediaDraftState.unpreparedPhotos(sendingMedia)
            val canSettle = mediaDraftState.captureSendSettlement()
            val sameDraftAndReply = captureDraftAndReplySettlement(owner.appState, owner.controller)
            var ownsLateDraft = false
            owner.mediaSender.sendStagedAttachments(
                sendingMedia,
                sendingDocuments,
                caption,
                preparedImageAttachments = mediaDraftState.preparedAttachments(),
                preparedDocumentAttachments = mediaDraftState.preparedDocumentAttachments(),
                keepPdfMetadata = keepPdfMetadata,
                unpreparedPhotos = unprepared,
                admission = admission.copy(canClearLateDraft = { ownsLateDraft }),
                onSettled = { lateSettlement ->
                    val sameShelf =
                        pendingMediaSlots == sendingMedia && pendingDocumentUris == sendingDocuments
                    if (lateSettlement) {
                        val canSettleLate = sameDraftAndReply() && canSettle(true) && sameShelf
                        ownsLateDraft = canSettleLate && onCaptionSettled()
                        if (ownsLateDraft) {
                            forgetSent(sendingMedia, sendingDocuments, unprepared.keys)
                        }
                    } else {
                        onCaptionSettled()
                        if (canSettle(false) && sameShelf) {
                            forgetSent(sendingMedia, sendingDocuments, unprepared.keys)
                        }
                    }
                },
                onAccepted = onAccepted,
                onRejected = onRejected,
                onAfterSend = {
                    onShown()
                    onAfterSend()
                },
            )
        }
    }

    /** Refuses more picks than one send takes, or a caption over the message limit, and says why. */
    private fun canStartSend(caption: String): Boolean {
        val withinLimit =
            !importedComposerExceedsLimit(
                pendingMediaSlots,
                pendingDocumentUris,
                MEDIA_PICKER_MAX_ITEMS,
                states.importedShareFiles::owns,
            )
        val captionTooLong = exceedsOutgoingMessageLimit(caption)
        when {
            !withinLimit -> owner.appState.present(R.string.share_import_recovered_limit)
            captionTooLong -> owner.appState.present(R.string.toast_message_too_long)
        }
        return withinLimit && !captionTooLong
    }

    /**
     * Drops the accepted picks from the shelf. The send never learned about a draft row the composer went on to store
     * for one of the [unprepared] photos, so that row is removed here or it would come back as a second copy.
     */
    private fun forgetSent(
        sendingMedia: List<PendingMediaSlot>,
        sendingDocuments: List<Uri>,
        unprepared: Set<String>,
    ) {
        sendingMedia.filter { it.id in unprepared }.forEach(mediaDraftState::releasePreparedPhoto)
        val acceptedIds = sendingMedia.map { it.id }.toSet()
        mediaDraftState.forgetAcceptedAttachments(
            acceptedIds,
            sendingDocuments.toSet(),
        )
        pendingMediaSlots = pendingMediaSlots.filterNot { it.id in acceptedIds }
        pendingDocumentUris =
            removeAcceptedDocumentOccurrences(pendingDocumentUris, sendingDocuments)
    }

    /**
     * The one attachment send for keyboard Send and dictation Send alike. Dictation's Send never sees the composer's
     * staged attachments, so it asks the controller for this same send; the updated reference keeps the registered
     * sender on the newest media owner. After any PDF consent, the caption is addressed to the chat's targeted agent,
     * like a typed text send. Consent and the staged picks are rechecked after the agent model gate, just before
     * the send claim. [handover] lets a dictation take its caption back until the first message is published.
     * [announceRefusal] is off for a sender that explains a refused send itself.
     */
    fun confirmAndSend(
        prompt: ComposerAgentPrompt,
        onResult: (Boolean) -> Unit,
        onCaptionSettled: () -> Boolean = { true },
        handover: StagedSendHandover = StagedSendHandover(),
        announceRefusal: Boolean = true,
    ) {
        val attempt = AttachmentSendAttempt(owner.appState, states.sendClaim, prompt, announceRefusal, onResult)
        val caption = attempt.caption
        val media = pendingMediaSlots
        val documents = pendingDocumentUris
        val sameRoute = owner.appState.captureAgentPromptRoute(owner.controller)
        val sameShelf = mediaDraftState.captureSendSettlement()
        val tappedDraft = owner.controller.tappedDraft()
        val choices = owner.mediaSender.pdfChoices
        choices.confirmThen(documents, attempt::cancelled, { attempt.settle(false) }) { consent ->
            if (!sameRoute() || !sameShelf() || !caption.isCurrent()) {
                attempt.settle(false)
                return@confirmThen
            }
            owner.appState.sendAgentAddressedCaption(owner.controller, caption, attempt::settle) { addressed ->
                val consentIsCurrent =
                    choices.consentMatchesPreparedDocuments(consent, mediaDraftState.preparedDocuments)
                val samePicks = pendingMediaSlots === media && pendingDocumentUris === documents
                val stillApproved = consentIsCurrent && samePicks && caption.isCurrent()
                if (!sameRoute() || !sameShelf() || !stillApproved) {
                    attempt.settle(false)
                } else {
                    val admission =
                        StagedSendAdmission(
                            draftCaption = caption.draftText,
                            canQueue = { sameRoute() && caption.isCurrent() },
                            handover = handover,
                            exactCaption = caption.exactText,
                            tappedDraft = tappedDraft,
                        )
                    val shown = attempt::markShown
                    sendWithCaption(addressed, attempt::settle, onCaptionSettled, consent, admission, shown)
                }
            }
        }
    }
}

/**
 * Captures the composer's draft text generation and reply selection when a staged send starts, so a later
 * durable completion (such as bubble Retry) only clears composer state that still belongs to this send.
 */
internal fun captureDraftAndReplySettlement(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): () -> Boolean {
    val account = controller.boundAccountRef
    val group = controller.group.groupIdHex
    val draftGeneration = account?.let { appState.messageDraftRepository.coordinated.generation(it, group) }
    val replyVersion = controller.replySelectionVersion
    val replyTarget = controller.replyingTo?.messageIdHex
    return {
        val draftCurrent =
            account == null ||
                draftGeneration == null ||
                (
                    account == controller.boundAccountRef &&
                        appState.messageDraftRepository.coordinated.isTextCurrent(account, group, draftGeneration)
                )
        val replyCurrent =
            controller.replySelectionVersion == replyVersion &&
                controller.replyingTo?.messageIdHex == replyTarget
        draftCurrent && replyCurrent
    }
}

/** Remembers the staged attachment state for [chat] and builds its owner; [onAfterSend] runs after an accepted send. */
@Composable
internal fun rememberConversationStagedAttachments(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    chat: ChatListItem,
    mediaSender: ConversationMediaSender,
    onAfterSend: () -> Unit,
): ConversationStagedAttachments {
    val context = LocalContext.current
    val states = rememberStagedAttachmentStates(appState, controller, chat, context)
    // Own prepared files above the details early return so staged media
    // survives the round trip; its UI is rendered only on this screen.
    val mediaDraftState =
        rememberConversationMediaDraftState(
            appState = appState,
            controller = controller,
            chatId = chat.id,
            mediaSlots = states.mediaSlots.value,
            documentShelf = DraftDocumentShelf(states.documentUris.value, states.documentDraftIds.value),
        )
    // [ConversationStagedAttachments.onExit] reads the committed draft, never one from an abandoned composition.
    SideEffect { states.activeMediaDraft.set(mediaDraftState) }
    return ConversationStagedAttachments(
        owner = StagedAttachmentOwner(appState, controller, chat, mediaSender, context),
        states = states,
        mediaDraftState = mediaDraftState,
        onAfterSend = onAfterSend,
    )
}

@Composable
private fun rememberStagedAttachmentStates(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    chat: ChatListItem,
    context: Context,
): StagedAttachmentStates {
    val conversationAccountRef = controller.boundAccountRef
    // The shelf survives process death (issue #531): capturing in landscape foregrounds the external camera app,
    // which can get the backgrounded host process killed. Camera captures are FileProvider URIs over app-owned
    // cache files and re-open after restore. Photo Picker / GET_CONTENT / document URIs carry session-scoped
    // read grants that do not survive, so a ghost URI degrades through the decode-failure toast path in
    // `sendStagedAttachments`. Keyed on chat.id so a conversation switch flushes the shelf instead of
    // carrying URIs from chat A into chat B.
    val importedShareAccount =
        appState.accounts
            .firstOrNull { it.label == conversationAccountRef }
            ?.accountIdHex
            .orEmpty()
    val mediaSlots =
        rememberSaveable(conversationAccountRef, chat.id, stateSaver = PendingMediaSlotListSaver) {
            mutableStateOf<List<PendingMediaSlot>>(emptyList())
        }
    val documentUris =
        rememberSaveable(conversationAccountRef, chat.id, stateSaver = UriListSaver) {
            mutableStateOf<List<Uri>>(emptyList())
        }
    val documentDraftIds =
        rememberSaveable(conversationAccountRef, chat.id, stateSaver = ComposerDocumentIdsSaver) {
            mutableStateOf<Map<String, String>>(emptyMap())
        }
    val importedShareFiles = remember(context) { PrivateShareFiles(context) }
    val sendClaim = remember(controller, chat.id) { StagedAttachmentSendClaim() }
    val mediaPreviewIndex = rememberSaveable(controller.boundAccountRef, chat.id) { mutableStateOf<Int?>(null) }
    val stagedDocument =
        remember(controller, conversationAccountRef, chat.id, appState.runtimeGeneration) {
            mutableStateOf<ComposerDocumentSelection?>(null)
        }
    val importedShareShelf =
        ImportedShareComposerShelf(
            mediaSlots,
            documentUris,
            documentDraftIds,
            conversationAccountRef,
            chat.group.groupIdHex,
        )
    val activeMediaDraft = remember { AtomicReference<ConversationMediaDraftState?>(null) }
    return StagedAttachmentStates(
        mediaSlots = mediaSlots,
        documentUris = documentUris,
        documentDraftIds = documentDraftIds,
        mediaPreviewIndex = mediaPreviewIndex,
        stagedDocument = stagedDocument,
        importedShareFiles = importedShareFiles,
        sendClaim = sendClaim,
        importedShareShelf = importedShareShelf,
        importedShareAccount = importedShareAccount,
        activeMediaDraft = activeMediaDraft,
    )
}

/** Restores and persists the imported-share shelf and stages newly shared items into this chat's draft. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationImportedShareEffects(staged: ConversationStagedAttachments) {
    val owner = staged.owner
    val appState = owner.appState
    val chat = owner.chat
    val importedShareShelf = staged.importedShareShelf
    ImportedShareShelf(
        staged.importedShareAccount,
        chat.group.groupIdHex,
        ImportedShareShelfProjection(
            staged.pendingMediaSlots.map { it.uri } + staged.pendingDocumentUris,
            staged.pendingDocumentUris,
        ),
        appState.inboundShareRevision,
    ) { restored ->
        val staging =
            restored.getOrElse {
                appState.present(R.string.share_import_storage)
                return@ImportedShareShelf
            }
        importedShareShelf.restore(staging, staged.importedShareFiles)
    }
    LaunchedEffect(
        chat.id,
        appState.inboundShareRevision,
        staged.pendingMediaSlots.size,
        staged.pendingDocumentUris.size,
    ) {
        val capped =
            appState.consumeInboundShareStreamsCapped(
                groupIdHex = chat.group.groupIdHex,
                existingMediaCount = staged.pendingMediaSlots.size,
                existingDocumentCount = staged.pendingDocumentUris.size,
                maxItems = MEDIA_PICKER_MAX_ITEMS,
            ) ?: return@LaunchedEffect
        val accepted = capped.accepted
        importedShareShelf.appendInbound(accepted, MEDIA_PICKER_MAX_ITEMS)
        val acceptedCount = accepted.mediaUris.size + accepted.documentUris.size
        appState.presentAttachmentAdmission(owner.context, acceptedCount, acceptedCount + capped.droppedCount)
    }
}

/**
 * Hosts the staged media draft's restore, document reader, preview reset and dictation-sender registration
 * effects. [imageDropImport] reports a drop still importing.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationStagedAttachmentEffects(
    staged: ConversationStagedAttachments,
    imageDropImport: ComposerImageDropImport,
) {
    val owner = staged.owner
    val appState = owner.appState
    val controller = owner.controller
    val chat = owner.chat
    val mediaDraftState = staged.mediaDraftState
    val nativeComposerCleanupRevision =
        appState.nativeComposerCleanupRevision(controller.boundAccountRef, controller.group.groupIdHex)
    LaunchedEffect(
        mediaDraftState,
        controller.boundAccountRef,
        chat.id,
        nativeComposerCleanupRevision,
        staged.pendingMediaSlots,
        staged.pendingDocumentUris,
    ) {
        mediaDraftState.restoreComposerAttachments(
            controller,
            staged.mediaSlotsState,
            staged.documentUrisState,
            staged.documentDraftIdsState,
            staged.importedShareFiles,
        )
    }
    ConversationStagedDocumentReader(staged)
    LaunchedEffect(staged.pendingMediaSlots.size, staged.pendingDocumentUris.size) {
        if (staged.pendingMediaSlots.isEmpty() && staged.pendingDocumentUris.isEmpty()) staged.mediaPreviewIndex = null
    }
    StagedAttachmentSenderRegistration(staged, imageDropImport)
}

@Suppress("FunctionNaming")
@Composable
private fun ConversationStagedDocumentReader(staged: ConversationStagedAttachments) {
    val appState = staged.owner.appState
    val controller = staged.owner.controller
    staged.stagedDocument?.let { selected ->
        val account = controller.boundAccountRef
        val runtime = appState.runtimeGeneration
        ComposerDocumentReader(
            selection = selected,
            appState = appState,
            account = account.toString(),
            sourceIsCurrent = {
                staged.stagedDocument === selected &&
                    account != null &&
                    appState.activeAccountRef == account &&
                    controller.boundAccountRef == account &&
                    appState.runtimeGeneration == runtime &&
                    selected.isCurrent(
                        staged.pendingDocumentUris,
                        staged.mediaDraftState.preparedDocuments,
                        staged.sendClaim.isHeld,
                    )
            },
            onDismiss = { if (staged.stagedDocument === selected) staged.stagedDocument = null },
        )
    }
}

/**
 * Dispatches a staged send for a non-composer sender (such as dictation) that owns its own blocked-send notice.
 * [handover] has no default, so such a sender always keeps the right to take its caption back.
 */
internal fun ConversationStagedAttachments.dispatchRegisteredSend(
    caption: String,
    handover: StagedSendHandover,
    onResult: (Boolean) -> Unit,
) = confirmAndSend(ComposerAgentPrompt(caption), onResult, handover = handover, announceRefusal = false)

/**
 * The send this composer offers to senders that bypass it. [newest] names the staged attachments at dispatch time,
 * which keeps a sender that outlives a media owner on the current one.
 */
internal fun ConversationStagedAttachments.registeredSender(
    imageDropImport: ComposerImageDropImport,
    newest: () -> ConversationStagedAttachments = { this },
): StagedAttachmentSender {
    val controller = owner.controller
    return StagedAttachmentSender(
        hasStaged = {
            val hasMedia = pendingMediaSlots.isNotEmpty() || pendingDocumentUris.isNotEmpty()
            controller.editingMessageId == null && (hasMedia || imageDropImport.isImporting)
        },
        isBusy = {
            val isReply = controller.replyingTo != null
            sendClaim.isHeld ||
                imageDropImport.isImporting ||
                mediaDraftState.blocksSend(pendingMediaSlots, pendingDocumentUris, isReply = isReply)
        },
        dispatch = { caption, handover, onResult -> newest().dispatchRegisteredSend(caption, handover, onResult) },
    )
}

/** Offers the staged send to senders that bypass the composer, such as dictation, while the screen is composed. */
@Suppress("FunctionNaming")
@Composable
private fun StagedAttachmentSenderRegistration(
    staged: ConversationStagedAttachments,
    imageDropImport: ComposerImageDropImport,
) {
    val controller = staged.owner.controller
    val currentStaged by rememberUpdatedState(staged)
    DisposableEffect(controller) {
        val sender = staged.registeredSender(imageDropImport) { currentStaged }
        controller.stagedAttachmentSender = sender
        onDispose { if (controller.stagedAttachmentSender === sender) controller.stagedAttachmentSender = null }
    }
}
