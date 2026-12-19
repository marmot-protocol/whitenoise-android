package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.matchesForwardMediaPayload
import dev.ipf.whitenoise.android.state.mediaReferencesFor

/** Whether the active forward picker may confirm submission right now; false while a local re-probe is pending. */
internal val LocalForwardConfirmEnabled = compositionLocalOf { true }

/** Supplies [enabled] to the forward picker confirm button without widening [ForwardMessagePickerFullScreen]. */
@Composable
@Suppress("FunctionNaming")
internal fun ForwardConfirmGate(
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalForwardConfirmEnabled provides enabled, content = content)
}

/** True when destinations are selected, review state allows confirmation, and no forward re-probe is pending. */
@Composable
internal fun forwardConfirmEnabled(
    selected: List<String>,
    needsReview: Boolean,
    query: String,
    folderId: String?,
): Boolean =
    LocalForwardConfirmEnabled.current &&
        selected.isNotEmpty() &&
        (!needsReview || query.isNotBlank() || folderId != null)

/** Overlay-facing forward state for one bubble, including confirmation gating during native re-probes. */
internal class MessageBubbleForwardOverlayState(
    val eligibility: ForwardEligibility?,
    val openPayload: ForwardMessagePayload?,
    val pickerVisible: Boolean,
    val confirmEnabled: Boolean,
    val canConfirm: () -> Boolean,
)

/** Computes the bubble's live forward overlay state and submission revalidation boundary. */
internal fun MessageBubbleForwardAvailability.overlayState(
    isActionMenuOpen: Boolean,
    surfaces: MessageBubbleSurfaceState,
    deleted: Boolean,
): MessageBubbleForwardOverlayState =
    overlayState(
        isActionMenuOpen = isActionMenuOpen,
        forwardSheetOpen = surfaces.forwardSheetOpen,
        forwardSnapshot = surfaces.forwardSnapshot,
        deleted = deleted,
    )

/** Computes the bubble's live forward overlay state from explicit sheet-open and snapshot fields. */
internal fun MessageBubbleForwardAvailability.overlayState(
    isActionMenuOpen: Boolean,
    forwardSheetOpen: Boolean,
    forwardSnapshot: ForwardMessagePayload?,
    deleted: Boolean,
): MessageBubbleForwardOverlayState {
    val currentEligibility = if (isActionMenuOpen || forwardSheetOpen) eligibility.value else null
    val livePayload = (currentEligibility as? ForwardEligibility.Eligible)?.payload
    // Text is self-contained; a media snapshot still needs an unchanged live source.
    val openPayload = forwardSnapshot?.takeIf { it.matchesLiveBubblePayload(livePayload) }
    val pickerVisible = forwardSheetOpen && !deleted && openPayload != null
    val reprobing = if (forwardSheetOpen) isReprobing.value else false
    val confirmEnabled = !reprobing || openPayload is ForwardMessagePayload.Text
    return MessageBubbleForwardOverlayState(
        eligibility = currentEligibility,
        openPayload = openPayload,
        pickerVisible = pickerVisible,
        confirmEnabled = confirmEnabled,
        canConfirm = {
            openPayload is ForwardMessagePayload.Text ||
                (openPayload != null && !isReprobing.value && openPayload.matchesLiveBubblePayload(resolvePayload()))
        },
    )
}

/** True when a captured bubble snapshot is self-contained text or matches [live] on forward-relevant media fields. */
private fun ForwardMessagePayload.matchesLiveBubblePayload(live: ForwardMessagePayload?): Boolean =
    when (this) {
        is ForwardMessagePayload.Text -> true
        is ForwardMessagePayload.Media ->
            live is ForwardMessagePayload.Media && matchesForwardMediaPayload(live, this)
    }

/** Recomputes bubble forward eligibility from live controller state so pre-recomposition edits cannot confirm. */
@Suppress("LongParameterList")
internal fun resolveLiveBubbleForwardPayload(
    controller: ConversationController,
    fallbackItem: TimelineMessage,
    fallbackEditState: EditState?,
    fallbackDeleted: Boolean,
    fallbackInvalidated: Boolean,
    fallbackPersistedFailure: Boolean,
    fallbackAttachments: MessageAttachmentSet,
    cachedAttachmentIndices: Set<Int>,
): ForwardMessagePayload? {
    val id = fallbackItem.record.messageIdHex
    val liveItem = controller.timeline.firstOrNull { it.record.messageIdHex == id } ?: fallbackItem
    val removed = id in controller.deletedMessageIds || id in controller.pendingTimelineRemovedMessageIds
    val liveDeleted = fallbackDeleted || removed || liveItem.projected?.deleted == true
    val liveInvalidated = fallbackInvalidated || liveItem.projected?.invalidationStatus != null
    val liveFailure =
        fallbackPersistedFailure || liveItem.projected?.let(::usesPersistedFailurePresentation) == true
    val liveEdit = controller.editsByTarget[id] ?: fallbackEditState
    val liveAttachments =
        if (liveItem === fallbackItem) {
            fallbackAttachments
        } else {
            MessageAttachmentSet.of(controller.mediaReferencesFor(liveItem))
        }
    val eligibility =
        messageBubbleForwardEligibility(
            item = liveItem,
            editState = liveEdit,
            deleted = liveDeleted,
            invalidated = liveInvalidated,
            persistedFailure = liveFailure,
            attachments = liveAttachments,
            cachedAttachmentIndices = cachedAttachmentIndices,
            nowSeconds = (System.currentTimeMillis() / BUBBLE_FORWARD_MILLIS_PER_SECOND).toULong(),
        )
    return (eligibility as? ForwardEligibility.Eligible)?.payload
}

private const val BUBBLE_FORWARD_MILLIS_PER_SECOND = 1000L

/** Retires an invalidated bubble forward picker and discards any persisted request entry it owned. */
internal fun retireInvalidBubbleForward(
    appState: WhiteNoiseAppState,
    surfaces: MessageBubbleSurfaceState,
    onActionMenuOpenChange: (Boolean) -> Unit,
) {
    surfaces.forwardRequestId?.let(appState.forwardRequestPersistence::discard)
    surfaces.forwardRequestId = null
    surfaces.forwardSheetOpen = false
    surfaces.forwardSnapshot = null
    onActionMenuOpenChange(false)
}

/** Persists open forward-picker selections into the encrypted store when a source owner exists. */
@Suppress("LongParameterList")
internal fun persistForwardSheetState(
    appState: WhiteNoiseAppState,
    requestId: String,
    sourceAccountRef: String?,
    originGroupIdHex: String,
    payloads: List<ForwardMessagePayload>,
    destinationAccountRef: String?,
    selectedGroupIds: List<String>,
    restored: Boolean,
) {
    if (sourceAccountRef == null) return
    appState.forwardRequestPersistence.persist(
        PendingForwardRequest(
            requestId,
            sourceAccountRef,
            originGroupIdHex,
            payloads,
            destinationAccountRef,
            selectedGroupIds,
        ),
        restored = restored,
    )
}

/**
 * Validates restored media forward requests against authoritative controller state, off-window MDK lookup for
 * unloaded rows, and off-main native availability before allowing confirmation. Preserves requests through
 * transient errors with bounded retry and discards only on authoritative invalidity or absence.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RestoredForwardMediaSheetHost(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
    restoration: ForwardPickerRestoration,
) {
    val validation = rememberRestoredForwardValidation(appState, controller, request)
    LaunchedEffect(request.requestId, validation.gate.shouldDiscard) {
        if (validation.gate.shouldDiscard) {
            restoration.dismiss()
            appState.forwardRequestPersistence.discard(request.requestId)
            appState.presentTransient(R.string.forward_restore_discarded)
        }
    }
    if (!validation.gate.shouldDiscard) {
        ForwardMessageSheet(
            appState = appState,
            payloads = request.payloads,
            sourceAccountRef = request.sourceAccountRef,
            originGroupIdHex = request.originGroupIdHex,
            onDismiss = restoration::dismiss,
            restoredRequest = request,
            confirmEnabled = validation.gate.confirmEnabled,
            canSubmit = validation.canSubmit,
            verifySubmit = validation.verifySubmit,
        )
    }
}
