package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentHandoffFile
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.media.acquireMediaFileForExternalOpenOrNull
import dev.ipf.whitenoise.android.ui.conversation.media.isSavingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.launchAttachmentSave
import dev.ipf.whitenoise.android.ui.conversation.media.localAttachmentBytes
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentFile
import dev.ipf.whitenoise.android.ui.conversation.media.openAttachmentContentUri
import dev.ipf.whitenoise.android.ui.conversation.media.presentMediaSaveOutcome
import dev.ipf.whitenoise.android.ui.conversation.media.releaseHandoffIfUndispatched
import dev.ipf.whitenoise.android.ui.conversation.media.rememberDocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.media.retainedMediaFileBytes
import dev.ipf.whitenoise.android.ui.conversation.media.saveDocumentWithFallback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal enum class ReceivedContactAction { View, Add }

/**
 * Saves the card's VCF to the user's document destination. [launchAttachmentSave] owns the save, so it finishes and
 * shows its one result after the card scrolls away or the chat closes.
 */
@Suppress("LongParameterList")
private fun saveReceivedContact(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    fallback: DocumentSaveFallback,
) = controller.launchAttachmentSave(
    messageIdHex = messageIdHex,
    attachmentIndex = attachmentIndex,
    reference = reference,
    save = { beforePublish ->
        val retained = retainedMediaFileBytes(controller, messageIdHex, attachmentIndex, mine)
        saveDocumentWithFallback(
            context = context,
            source =
                materializeDocumentFile(context, controller, messageIdHex, attachmentIndex, reference, retained),
            fileName = reference.fileName,
            mediaType = VCARD_MIME_TYPE,
            fallback = fallback,
            beforePublish = beforePublish,
        )
    },
    report = { outcome ->
        controller.appState.presentMediaSaveOutcome(
            outcome = outcome,
            successTitleRes = R.string.contact_vcf_saved,
            failureTitleRes = R.string.contact_action_failed,
            operationCode = "CONTACT_CARD_SAVE",
        )
    },
)

/**
 * Reads a raw `.vcf` attachment's contact from bytes this device already holds,
 * so a file sent without the name/phone caption still draws the contact card.
 * Never starts a download: the file card's Documents policy owns fetching, and
 * each cache revision re-reads until the bytes land.
 */
@Composable
internal fun rememberLocalVCardContact(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    messageIdHex: String,
    attachment: IndexedValue<MediaAttachmentReferenceFfi>?,
    mine: Boolean,
): SharedContact? {
    var contact by remember(controller, messageIdHex, attachment) { mutableStateOf<SharedContact?>(null) }
    val cacheRevision by appState.mediaCacheRevision.collectAsState()
    LaunchedEffect(controller, messageIdHex, attachment, cacheRevision) {
        if (attachment == null || contact != null) {
            return@LaunchedEffect
        }
        val bytes =
            runCatchingCancellable {
                // A vCard over the parse limit is rejected anyway, so it is never read past that limit either.
                localAttachmentBytes(
                    controller,
                    messageIdHex,
                    attachment.index,
                    mine,
                    maxBytes = MAX_VCARD_BYTES.toLong(),
                    previewMediaType = VCARD_MIME_TYPE,
                )
            }.getOrNull() ?: return@LaunchedEffect
        contact = withContext(Dispatchers.Default) { parseSingleVCard(bytes) }
    }
    return contact
}

/** The card owns one exact encrypted VCF and starts its download only after an explicit action. */
@Composable
// Compose UI and native fetch share one guarded action state machine.
@Suppress("FunctionNaming", "CyclomaticComplexMethod")
internal fun ReceivedContactActions(
    contact: SharedContact,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ownerAccount = controller.boundAccountRef
    val ownerGroup = controller.group.groupIdHex
    val documentSaveFallback = rememberDocumentSaveFallback(appState, ownerGroup)
    var busy by remember(controller, messageIdHex, attachmentIndex, reference.sourceEpoch) { mutableStateOf(false) }
    var error by
        remember(controller, messageIdHex, attachmentIndex, reference.sourceEpoch) {
            mutableStateOf<String?>(null)
        }
    val labels = receivedContactActionLabels()

    /** Recheck the destination after the potentially slow native fetch and before any external activity. */
    fun ownerCurrent(): Boolean =
        controller.boundAccountRef == ownerAccount &&
            controller.group.groupIdHex == ownerGroup &&
            appState.activeAccountRef == ownerAccount

    /** A save outlives this card, so a card shown again during its save is still busy. */
    fun isBusy(): Boolean = busy || controller.isSavingAttachment(messageIdHex, attachmentIndex)

    /** Start one exact-attachment action; cancellation cannot dispatch a stale contact to Android. */
    fun runAction(action: ReceivedContactAction) {
        if (isBusy() || !ownerCurrent()) return
        busy = true
        error = null
        scope.launch {
            try {
                error =
                    executeReceivedContactAction(
                        action = action,
                        context = context,
                        controller = controller,
                        messageIdHex = messageIdHex,
                        attachmentIndex = attachmentIndex,
                        reference = reference,
                        mine = mine,
                        labels = labels,
                        ownerCurrent = ::ownerCurrent,
                    )
            } finally {
                busy = false
            }
        }
    }

    ContactMessageBubble(
        contact = contact,
        busy = isBusy(),
        error = error,
        onView = { runAction(ReceivedContactAction.View) },
        onAdd = { runAction(ReceivedContactAction.Add) },
        onSave = {
            if (!isBusy() && ownerCurrent()) {
                error = null
                saveReceivedContact(
                    context = context,
                    controller = controller,
                    messageIdHex = messageIdHex,
                    attachmentIndex = attachmentIndex,
                    reference = reference,
                    mine = mine,
                    fallback = documentSaveFallback,
                )
            }
        },
    )
}

internal data class ReceivedContactActionLabels(
    val unavailable: String,
    val invalid: String,
    val failed: String,
    val noHandler: String,
    val storageFull: String,
)

/** The localized outcomes a contact action can show under the card. */
@Composable
private fun receivedContactActionLabels() =
    ReceivedContactActionLabels(
        unavailable = stringResource(R.string.media_couldnt_load),
        invalid = stringResource(R.string.contact_invalid_vcard),
        failed = stringResource(R.string.contact_action_failed),
        noHandler = stringResource(R.string.media_no_app_to_open),
        storageFull = stringResource(R.string.error_storage_full),
    )

/** Runs one contact action on the exact received file, and returns the failure to show, or null. */
@Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
private suspend fun executeReceivedContactAction(
    action: ReceivedContactAction,
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    labels: ReceivedContactActionLabels,
    ownerCurrent: () -> Boolean,
): String? {
    return try {
        val file =
            acquireMediaFileForExternalOpenOrNull(
                context = context,
                controller = controller,
                messageIdHex = messageIdHex,
                attachmentIndex = attachmentIndex,
                reference = reference,
                mine = mine,
                mimeTypeOverride = VCARD_MIME_TYPE,
            )
        try {
            if (!ownerCurrent()) return null
            if (file == null) return labels.unavailable
            val parsed = withContext(Dispatchers.IO) { validatedReceivedVCard(file) }
            if (!ownerCurrent()) return null
            if (parsed == null) return labels.invalid
            dispatchReceivedContactViewOrAdd(action, context, file, reference, parsed, labels, ownerCurrent)
        } finally {
            file.releaseHandoffIfUndispatched()
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: MarmotKitException.StorageFull) {
        if (ownerCurrent()) labels.storageFull else null
    } catch (_: java.io.IOException) {
        if (ownerCurrent()) labels.failed else null
    } catch (_: RuntimeException) {
        if (ownerCurrent()) labels.failed else null
    }
}

/**
 * Resolves the handoff or FileProvider URI for a validated vCard and launches the view/add intent, unless
 * [ownerCurrent] says the card's screen changed meanwhile.
 */
@Suppress("LongParameterList") // One launch needs the file, its attachment, the parsed card and the outcome labels.
internal suspend fun dispatchReceivedContactViewOrAdd(
    action: ReceivedContactAction,
    context: Context,
    file: File,
    reference: MediaAttachmentReferenceFfi,
    parsed: SharedContact,
    labels: ReceivedContactActionLabels,
    ownerCurrent: () -> Boolean,
): String? {
    // The link keeps the attachment's own type, as any other open of this file records it. Recording it reads the disk.
    val uri =
        withContext(Dispatchers.IO) {
            openAttachmentContentUri(context, file, reference.fileName, reference.mediaType)
        }
    if (!ownerCurrent()) return null
    if (uri == null) return labels.unavailable
    val intent =
        if (action == ReceivedContactAction.View) {
            viewReceivedContactIntent(uri)
        } else {
            addReceivedContactIntent(uri, parsed)
        }
    return when (launchReceivedContactIntent(intent, context::startActivity)) {
        ContactLaunchResult.Started -> {
            (file as? AttachmentHandoffFile)?.handoff?.markDispatched()
            null
        }
        ContactLaunchResult.NoHandler -> labels.noHandler
        ContactLaunchResult.Failed -> labels.failed
    }
}
