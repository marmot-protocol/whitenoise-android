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
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentHandoffFile
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentDestinationCancelledException
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentFolderUnavailableException
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.media.acquireMediaFileForExternalOpenOrNull
import dev.ipf.whitenoise.android.ui.conversation.media.localAttachmentBytes
import dev.ipf.whitenoise.android.ui.conversation.media.materializeMediaFile
import dev.ipf.whitenoise.android.ui.conversation.media.openAttachmentContentUri
import dev.ipf.whitenoise.android.ui.conversation.media.releaseHandoffIfUndispatched
import dev.ipf.whitenoise.android.ui.conversation.media.rememberDocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.media.saveDocumentWithFallback
import dev.ipf.whitenoise.android.ui.conversation.media.trackAttachmentSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class ReceivedContactAction { View, Add, Save }

/**
 * Saves the card according to the user's explicit document save destination setting, removing any unfinished entry if
 * its conversation owner changed while writing, or if signing out or wiping [account] cancelled the save.
 */
@Suppress("LongParameterList")
private suspend fun saveReceivedContactDocument(
    context: Context,
    account: String?,
    file: File,
    fileName: String,
    fallback: DocumentSaveFallback,
    ownerCurrent: () -> Boolean,
): Boolean =
    trackAttachmentSave(account) {
        val saveContext = currentCoroutineContext()
        saveDocumentWithFallback(
            context = context,
            source = file,
            fileName = fileName,
            mediaType = VCARD_MIME_TYPE,
            fallback = fallback,
            beforePublish = {
                saveContext.ensureActive()
                if (!ownerCurrent()) throw CancellationException("contact card owner changed")
            },
        )
    }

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
    val labels =
        ReceivedContactActionLabels(
            unavailable = stringResource(R.string.media_couldnt_load),
            invalid = stringResource(R.string.contact_invalid_vcard),
            failed = stringResource(R.string.contact_action_failed),
            noHandler = stringResource(R.string.media_no_app_to_open),
            saved = stringResource(R.string.contact_vcf_saved),
            saveCancelled = stringResource(R.string.document_save_cancelled),
            folderUnavailable = stringResource(R.string.document_save_folder_unavailable),
        )

    /** Recheck the destination after the potentially slow native fetch and before any external activity. */
    fun ownerCurrent(): Boolean =
        controller.boundAccountRef == ownerAccount &&
            controller.group.groupIdHex == ownerGroup &&
            appState.activeAccountRef == ownerAccount

    /** Start one exact-attachment action; cancellation cannot dispatch a stale contact to Android. */
    fun runAction(action: ReceivedContactAction) {
        if (busy || !ownerCurrent()) return
        busy = true
        error = null
        scope.launch {
            try {
                error =
                    executeReceivedContactAction(
                        action = action,
                        context = context,
                        controller = controller,
                        appState = appState,
                        ownerAccount = ownerAccount,
                        messageIdHex = messageIdHex,
                        attachmentIndex = attachmentIndex,
                        reference = reference,
                        mine = mine,
                        fallback = documentSaveFallback,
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
        busy = busy,
        error = error,
        onView = { runAction(ReceivedContactAction.View) },
        onAdd = { runAction(ReceivedContactAction.Add) },
        onSave = { runAction(ReceivedContactAction.Save) },
    )
}

private data class ReceivedContactActionLabels(
    val unavailable: String,
    val invalid: String,
    val failed: String,
    val noHandler: String,
    val saved: String,
    val saveCancelled: String,
    val folderUnavailable: String,
)

@Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod")
private suspend fun executeReceivedContactAction(
    action: ReceivedContactAction,
    context: Context,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    ownerAccount: String?,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    fallback: DocumentSaveFallback,
    labels: ReceivedContactActionLabels,
    ownerCurrent: () -> Boolean,
): String? {
    return try {
        val file =
            if (action == ReceivedContactAction.Save) {
                materializeMediaFile(context, controller, messageIdHex, attachmentIndex, reference, mine)
            } else {
                acquireMediaFileForExternalOpenOrNull(
                    context = context,
                    controller = controller,
                    messageIdHex = messageIdHex,
                    attachmentIndex = attachmentIndex,
                    reference = reference,
                    mine = mine,
                    mimeTypeOverride = VCARD_MIME_TYPE,
                )
            }
        try {
            if (!ownerCurrent()) return null
            if (file == null) return labels.unavailable
            if (action == ReceivedContactAction.Save) {
                val success =
                    saveReceivedContactDocument(
                        context = context,
                        account = ownerAccount,
                        file = file,
                        fileName = reference.fileName,
                        fallback = fallback,
                        ownerCurrent = ownerCurrent,
                    )
                if (ownerCurrent() && success) appState.present(labels.saved)
                return if (ownerCurrent() && !success) labels.failed else null
            }
            val parsed = withContext(Dispatchers.IO) { validatedReceivedVCard(file) }
            if (!ownerCurrent()) return null
            if (parsed == null) return labels.invalid
            dispatchReceivedContactViewOrAdd(action, context, file, parsed, labels)
        } finally {
            file.releaseHandoffIfUndispatched()
        }
    } catch (_: DocumentDestinationCancelledException) {
        if (ownerCurrent()) appState.present(labels.saveCancelled)
        null
    } catch (_: DocumentFolderUnavailableException) {
        if (ownerCurrent()) labels.folderUnavailable else null
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: java.io.IOException) {
        if (ownerCurrent()) labels.failed else null
    } catch (_: RuntimeException) {
        if (ownerCurrent()) labels.failed else null
    }
}

/** Resolves the handoff or FileProvider URI for a validated vCard and launches the view/add intent. */
private fun dispatchReceivedContactViewOrAdd(
    action: ReceivedContactAction,
    context: Context,
    file: File,
    parsed: SharedContact,
    labels: ReceivedContactActionLabels,
): String? {
    val uri = openAttachmentContentUri(context, file) ?: return labels.unavailable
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
