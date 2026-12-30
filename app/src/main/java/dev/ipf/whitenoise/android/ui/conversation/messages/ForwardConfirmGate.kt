package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.core.isSourceExpiredAt
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.core.withTextDeadline
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentSetFor
import dev.ipf.whitenoise.android.state.isForwardOwnerSignedIn
import dev.ipf.whitenoise.android.state.localExpirySeconds
import dev.ipf.whitenoise.android.state.matchesForwardMediaPayload
import dev.ipf.whitenoise.android.state.restrictsLocalMessageActions
import dev.ipf.whitenoise.android.ui.share.DestinationPickerConfirmButton

/** Whether the active forward picker may confirm submission right now; false while a local re-probe is pending. */
internal val LocalForwardConfirmEnabled = compositionLocalOf { true }

/** Whether confirm keeps the picker dialog visibly open until async pre-submit verification succeeds. */
internal val LocalForwardDeferConfirmDismiss = compositionLocalOf { false }

/** Synchronously notified when the picker dialog begins dismissing so async verification cancels immediately. */
internal val LocalForwardOnDismissStart = compositionLocalOf<() -> Unit> { {} }

/** Synchronously notified when recipient selection or destination account changes during verification. */
internal val LocalForwardOnSelectionMutated = compositionLocalOf<() -> Unit> { {} }

/** A specific failure from starting the forwarding session, when known to the submit coordinator. */
internal val LocalForwardStartFailure = compositionLocalOf<Int?> { null }

/** Supplies confirmation, dismissal-start and async-failure signals to the forward picker without widening its API. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ForwardConfirmGate(
    enabled: Boolean,
    deferConfirmDismiss: Boolean = false,
    onDismissStart: () -> Unit = {},
    onSelectionMutated: () -> Unit = {},
    @StringRes startFailure: Int? = null,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalForwardConfirmEnabled provides enabled,
        LocalForwardDeferConfirmDismiss provides deferConfirmDismiss,
        LocalForwardOnDismissStart provides onDismissStart,
        LocalForwardOnSelectionMutated provides onSelectionMutated,
        LocalForwardStartFailure provides startFailure,
        content = content,
    )
}

/** Synchronously invalidates in-flight verification and replaces [selectedGroups] with [next]. */
internal fun applyForwardSelection(
    onSelectionMutated: () -> Unit,
    selectedGroups: MutableState<ArrayList<String>>,
    next: List<String>,
) {
    onSelectionMutated()
    selectedGroups.value = ArrayList(next)
}

/** Renders the forward picker's sticky confirm bar, deferring dialog dismissal when async verification owns it. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ForwardPickerConfirmBar(
    selected: List<String>,
    needsReview: Boolean,
    query: String,
    folderId: String?,
    selectedAccountRef: String?,
    originGroupIdHex: String,
    appState: WhiteNoiseAppState,
    onReview: () -> Unit,
    onForward: (String, List<String>) -> Boolean,
    onDismiss: () -> Unit,
    onStartFailed: () -> Unit,
) {
    val deferDismiss = LocalForwardDeferConfirmDismiss.current
    DestinationPickerConfirmButton(
        label = forwardConfirmLabel(selected.size),
        icon = R.drawable.ic_forward,
        needsReview = needsReview,
        enabled = forwardConfirmEnabled(selected, needsReview, query, folderId),
        onClick = {
            if (needsReview) {
                onReview()
            } else {
                val owner = selectedAccountRef?.takeIf { appState.isForwardOwnerSignedIn(it) }
                val recipients = forwardRecipientGroupIds(selected, originGroupIdHex)
                val dismissOnAccept: () -> Unit = if (deferDismiss) ({}) else onDismiss
                val accepted =
                    owner != null && confirmForwardTargets(recipients, { onForward(owner, it) }, dismissOnAccept)
                if (!accepted) onStartFailed()
            }
        },
        modifier = Modifier.fillMaxWidth().testTag("forward.confirm"),
    )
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
    localActionsRestricted: Boolean = false,
): MessageBubbleForwardOverlayState =
    overlayState(
        isActionMenuOpen = isActionMenuOpen,
        forwardSheetOpen = surfaces.forwardSheetOpen,
        forwardSnapshot = surfaces.forwardSnapshot,
        deleted = deleted,
        localActionsRestricted = localActionsRestricted,
    )

/**
 * Computes the bubble's live forward overlay state from explicit sheet-open and snapshot fields. The bubble recomposes
 * at its source's disappearing deadline, and a text snapshot whose source is gone or past [nowSeconds] closes the
 * picker (#6383).
 */
internal fun MessageBubbleForwardAvailability.overlayState(
    isActionMenuOpen: Boolean,
    forwardSheetOpen: Boolean,
    forwardSnapshot: ForwardMessagePayload?,
    deleted: Boolean,
    localActionsRestricted: Boolean = false,
    nowSeconds: ULong = forwardEpochSecondsNow(),
): MessageBubbleForwardOverlayState {
    val currentEligibility = if (isActionMenuOpen || forwardSheetOpen) eligibility.value else null
    val livePayload = (currentEligibility as? ForwardEligibility.Eligible)?.payload
    // Text keeps its body until its source is gone, and a media snapshot still needs an unchanged live source.
    val openPayload =
        forwardSnapshot?.takeIf { !localActionsRestricted && matchesLiveBubblePayload(it, livePayload, nowSeconds) }
    val pickerVisible = forwardSheetOpen && !deleted && openPayload != null
    val reprobing = if (forwardSheetOpen) isReprobing.value else false
    val confirmEnabled = !reprobing || openPayload is ForwardMessagePayload.Text
    return MessageBubbleForwardOverlayState(
        eligibility = currentEligibility,
        openPayload = openPayload,
        pickerVisible = pickerVisible,
        confirmEnabled = confirmEnabled,
        // Confirm re-reads the current row and clock, so a change not yet recomposed still stops the send (#6383).
        canConfirm = {
            val now = forwardEpochSecondsNow()
            !localActionsRestricted &&
                when (openPayload) {
                    null -> false
                    is ForwardMessagePayload.Text -> matchesLiveBubblePayload(openPayload, null, now)
                    is ForwardMessagePayload.Media ->
                        !isReprobing.value && matchesLiveBubblePayload(openPayload, resolvePayload(), now)
                }
        },
    )
}

/**
 * True when a captured bubble snapshot can still be sent: text whose source is not gone or past its deadline at
 * [nowSeconds] (#6383), or media that matches [live] on forward-relevant fields.
 */
private fun MessageBubbleForwardAvailability.matchesLiveBubblePayload(
    snapshot: ForwardMessagePayload,
    live: ForwardMessagePayload?,
    nowSeconds: ULong,
): Boolean =
    when (snapshot) {
        is ForwardMessagePayload.Text -> !isTextSourceGone() && !snapshot.isSourceExpiredAt(nowSeconds)
        is ForwardMessagePayload.Media ->
            live is ForwardMessagePayload.Media && matchesForwardMediaPayload(live, snapshot)
    }

/**
 * Recomputes bubble forward eligibility from live controller state so pre-recomposition edits cannot confirm. A text
 * whose record has no deadline from MDK yet, such as a pending send's, takes the deadline its row hides at (#6383).
 */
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
    retainedLocalOnlyIndices: Set<Int> = emptySet(),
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
            controller.attachmentSetFor(liveItem)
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
            retainedLocalOnlyIndices = retainedLocalOnlyIndices,
            nowSeconds = (System.currentTimeMillis() / BUBBLE_FORWARD_MILLIS_PER_SECOND).toULong(),
        ).withTextDeadline { controller.localExpirySeconds(liveItem) }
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
 * Validates restored media and text forward requests against authoritative controller state, off-window MDK lookup
 * for unloaded rows, and off-main native availability before allowing confirmation. Preserves requests through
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
            payloads = validation.payloads,
            sourceAccountRef = request.sourceAccountRef,
            originGroupIdHex = request.originGroupIdHex,
            onDismiss = restoration::dismiss,
            restoredRequest = request,
            confirmEnabled = validation.gate.confirmEnabled,
            canSubmit = validation.canSubmit,
            verifySubmit = validation.verifySubmit,
            sourceActionsRestricted = { controller.restrictsLocalMessageActions },
        )
    }
}
