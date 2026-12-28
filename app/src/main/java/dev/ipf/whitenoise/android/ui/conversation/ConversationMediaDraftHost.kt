@file:Suppress("FunctionNaming") // Compose hosts of the conversation's photo draft.

package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAcceptanceToken
import dev.ipf.whitenoise.android.ui.conversation.media.LocalPendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.conversation.media.MediaPreviewScreen
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorDialog
import java.util.UUID

/** Retains the staged shelf and its native identities for this conversation. */
@Composable
internal fun rememberConversationMediaDraftState(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    chatId: String,
    mediaSlots: List<PendingMediaSlot>,
    documentShelf: DraftDocumentShelf,
): ConversationMediaDraftState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pendingCameraFiles = LocalPendingCameraCaptureFiles.current
    val messages =
        PhotoEditorMessages(
            animationNotEditable = stringResource(R.string.photo_editor_not_editable_animation),
            sourceNotEditable = stringResource(R.string.photo_editor_not_editable_source),
            sourceUnavailable = stringResource(R.string.photo_editor_source_unavailable),
            saveFailed = stringResource(R.string.photo_editor_save_failed),
            budgetExceeded = stringResource(R.string.photo_editor_budget_exceeded),
        )
    val state =
        remember(
            appState,
            controller,
            chatId,
            controller.boundAccountRef,
            context,
            scope,
            messages,
            pendingCameraFiles,
        ) {
            ConversationMediaDraftState(appState, controller, context, scope, messages, pendingCameraFiles)
        }
    SideEffect { state.updateInputs(mediaSlots, documentShelf.uris, controller.boundAccountRef, documentShelf.ids) }
    LaunchedEffect(state, mediaSlots, documentShelf, controller.boundAccountRef) { state.prepareMissingAttachments() }
    DisposableEffect(state, chatId) { onDispose(state::dispose) }
    return state
}

/** Retains one caption acceptance generation across preview recompositions and staged-media edits. */
@Composable
@Suppress("LongMethod") // Preview callbacks intentionally share one snapshot of the staged attachment list.
internal fun ConversationMediaDraftContent(
    state: ConversationMediaDraftState,
    chatId: String,
    mediaSlots: List<PendingMediaSlot>,
    documentUris: List<Uri>,
    onMediaSlotsChange: (List<PendingMediaSlot>) -> Unit,
    onDocumentUrisChange: (List<Uri>) -> Unit,
    mediaSender: ConversationMediaSender,
    chatTitle: String,
    composerText: () -> ComposerAcceptanceToken,
    onCaptionAccepted: (seededCaption: ComposerAcceptanceToken) -> Unit,
    onAddPhotos: () -> Unit,
    onAddDocuments: () -> Unit,
    onAfterSend: () -> Unit,
    previewIndex: Int? = 0,
    onClosePreview: (() -> Unit)? = null,
) {
    val previewStateHolder = rememberSaveableStateHolder()
    val previewKey =
        rememberSaveable(previewIndex) {
            java.util.UUID
                .randomUUID()
                .toString()
        }
    DisposableEffect(previewKey, onClosePreview != null) {
        onDispose {
            if (onClosePreview != null) previewStateHolder.removeState(previewKey)
        }
    }
    val hasStagedAttachments = mediaSlots.isNotEmpty() || documentUris.isNotEmpty()
    if (previewIndex != null && hasStagedAttachments) {
        // Preserve the caption's acceptance generation for the lifetime of this
        // preview; recomposition must not rebind its eventual callback to newer text.
        val seededCaption = remember(state, chatId) { composerText() }
        val preparedPreviews = remember(state.backedPhotos, state.preparedPhotos) { state.preparedPreviews() }
        previewStateHolder.SaveableStateProvider(if (onClosePreview == null) chatId else previewKey) {
            androidx.compose.runtime.CompositionLocalProvider(
                dev.ipf.whitenoise.android.ui.conversation.media.LocalPickMediaDomains provides
                    state::pickedMediaDomain,
            ) {
                MediaPreviewScreen(
                    interactive = state.activeEditor == null,
                    mediaSlots = mediaSlots,
                    documentUris = documentUris,
                    chatTitle = chatTitle,
                    initialCaption = seededCaption.text,
                    previewOnly = onClosePreview != null,
                    initialIndex = previewIndex,
                    onDismiss = {
                        if (onClosePreview != null) {
                            onClosePreview()
                        } else {
                            mediaSlots.forEach(state::releasePreparedPhoto)
                            documentUris.forEach(state::releasePreparedDocument)
                            onMediaSlotsChange(emptyList())
                            onDocumentUrisChange(emptyList())
                        }
                    },
                    onSend = { caption, onResult ->
                        val canSettle = state.captureSendSettlement()
                        mediaSender.sendStagedAttachments(
                            mediaSlots,
                            documentUris,
                            caption,
                            preparedImageAttachments = state.preparedAttachments(),
                            preparedDocumentAttachments = state.preparedDocumentAttachments(),
                            onSettled = { lateSettlement ->
                                if (canSettle(lateSettlement)) {
                                    state.forgetAcceptedAttachments(
                                        mediaSlots.mapTo(linkedSetOf()) { it.id },
                                        documentUris.toSet(),
                                    )
                                    onMediaSlotsChange(emptyList())
                                    onDocumentUrisChange(emptyList())
                                    onCaptionAccepted(seededCaption)
                                }
                            },
                            onAccepted = { onResult(true) },
                            onRejected = { onResult(false) },
                            onAfterSend = onAfterSend,
                        )
                    },
                    onRemoveAt = { index ->
                        mediaSlots.getOrNull(index)?.let(state::releasePreparedPhoto)
                        onMediaSlotsChange(mediaSlots.filterIndexed { itemIndex, _ -> itemIndex != index })
                    },
                    onRemoveDocumentAt = { index ->
                        onDocumentUrisChange(
                            removeStagedDocumentAt(documentUris, index, state::releasePreparedDocument),
                        )
                    },
                    onAddPhotos = onAddPhotos,
                    onAddDocuments = onAddDocuments,
                    onEditMediaAt = {
                        index,
                        origin,
                        ->
                        mediaSlots.getOrNull(index)?.let { state.openEditor(it, origin) }
                    },
                    preparedPhotoPreviews = preparedPreviews,
                    preparedMedia = state.preparedPhotos,
                    preparingPhotoSlotIds = state.preparingSlotIds,
                    nonEditableMediaSlotIds = state.nonEditableDescriptions.keys,
                    nonEditableMediaDescriptions = state.nonEditableDescriptions,
                    onCollectionChange = { order ->
                        val keptIds = order.media.mapTo(mutableSetOf()) { it.id }
                        mediaSlots.filterNot { it.id in keptIds }.forEach(state::releasePreparedPhoto)
                        documentUris.filterNot { it in order.documents }.forEach(state::releasePreparedDocument)
                        onMediaSlotsChange(order.media)
                        onDocumentUrisChange(order.documents)
                    },
                )
            }
        }
    }

    state.activeEditor?.let { editor ->
        PhotoEditorDialog(
            previewBitmap = editor.previewBitmap,
            sourceInfo = editor.photo.sourceInfo,
            stateHolder = editor.stateHolder,
            onCancel = { state.dismissEditor(editor) },
            origin = editor.origin,
            ownerKey = editor,
            onSave = { recipe, quality, onSaved -> state.saveEditor(editor, recipe, quality, onSaved) },
        )
    }
}
