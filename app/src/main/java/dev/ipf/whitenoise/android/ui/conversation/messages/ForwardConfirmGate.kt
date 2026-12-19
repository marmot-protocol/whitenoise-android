package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.matchesForwardMediaPayload
import dev.ipf.whitenoise.android.state.mediaReferencesFor
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentSlotsWithStatus
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload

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

/** Settled native availability verdict for one restored forward request under an exact owner and revision. */
private data class RestoredProbeVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val revision: Long,
    val queriedSlots: List<ForwardLocalAttachmentSlot>,
    val available: Set<ForwardLocalAttachmentSlot>,
    val authoritative: Boolean,
) {
    /** True when this verdict matches the active owner, cache revision and slot list. */
    fun matches(
        account: String?,
        generation: Int,
        currentRevision: Long,
        slots: List<ForwardLocalAttachmentSlot>,
    ): Boolean =
        accountRef == account &&
            runtimeGeneration == generation &&
            revision == currentRevision &&
            queriedSlots == slots

    /** True when every slot in [slots] settled authoritatively as available. */
    fun satisfies(slots: List<ForwardLocalAttachmentSlot>): Boolean = authoritative && available.containsAll(slots)

    /** True when [slot] settled authoritatively as available for the active owner and revision. */
    fun authorizes(
        account: String?,
        generation: Int,
        currentRevision: Long,
        slot: ForwardLocalAttachmentSlot,
    ): Boolean =
        accountRef == account &&
            runtimeGeneration == generation &&
            revision == currentRevision &&
            authoritative &&
            slot in available

    companion object {
        /** Runs one restored-request native probe if no authoritative verdict already covers [missingSlots]. */
        @Suppress("LongParameterList")
        suspend fun probe(
            appState: WhiteNoiseAppState,
            controller: ConversationController,
            account: String?,
            generation: Int,
            queriedRevision: Long,
            missingSlots: List<ForwardLocalAttachmentSlot>,
            existing: RestoredProbeVerdict?,
        ): RestoredProbeVerdict? {
            val alreadyAuthoritative =
                existing != null &&
                    existing.matches(account, generation, queriedRevision, missingSlots) &&
                    existing.authoritative
            if (alreadyAuthoritative) return existing
            val outcome = controller.resolveLocalForwardAttachmentSlotsWithStatus(missingSlots)
            val sameContext =
                appState.activeAccountRef == account &&
                    appState.runtimeGeneration == generation &&
                    appState.mediaCacheRevision.value == queriedRevision
            return if (sameContext) {
                RestoredProbeVerdict(
                    account,
                    generation,
                    queriedRevision,
                    missingSlots,
                    outcome.available,
                    outcome.authoritative,
                )
            } else {
                existing
            }
        }
    }
}

/** Aggregates tri-state live validation across restored media payloads (Invalid > Pending > Valid). */
private fun restoredMediaSourceState(
    controller: ConversationController,
    mediaPayloads: List<ForwardMessagePayload.Media>,
): ForwardMediaSourceState {
    var anyPending = false
    for (media in mediaPayloads) {
        when (controller.validateLiveMediaForwardPayload(media, allowOffWindowRetained = false)) {
            ForwardMediaSourceState.Invalid -> return ForwardMediaSourceState.Invalid
            ForwardMediaSourceState.Pending -> anyPending = true
            ForwardMediaSourceState.Valid -> Unit
        }
    }
    return if (anyPending) ForwardMediaSourceState.Pending else ForwardMediaSourceState.Valid
}

/**
 * Validates restored media forward requests against authoritative controller state and off-main native availability
 * before allowing confirmation, preserving the request while timeline loading or transient probe errors remain
 * pending and discarding only on authoritative invalidity or absence.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RestoredForwardMediaSheetHost(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
    restoration: ForwardPickerRestoration,
) {
    val mediaPayloads = remember(request) { request.payloads.filterIsInstance<ForwardMessagePayload.Media>() }
    val mediaCacheRevision by appState.mediaCacheRevision.collectAsState()
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val sourceState = restoredMediaSourceState(controller, mediaPayloads)
    val missingSlots =
        mediaPayloads
            .flatMap { it.localForwardSlots() }
            .distinct()
            .filterNot { controller.hasCachedAttachment(it.messageIdHex, it.attachmentIndex) }
    var probeVerdict by remember(request.requestId) { mutableStateOf<RestoredProbeVerdict?>(null) }
    val queriedRevision = mediaCacheRevision
    LaunchedEffect(request.requestId, account, generation, queriedRevision, missingSlots, sourceState) {
        if (missingSlots.isNotEmpty() && sourceState != ForwardMediaSourceState.Invalid) {
            probeVerdict =
                RestoredProbeVerdict.probe(
                    appState,
                    controller,
                    account,
                    generation,
                    queriedRevision,
                    missingSlots,
                    probeVerdict,
                )
        }
    }
    val settled = probeVerdict?.takeIf { it.matches(account, generation, queriedRevision, missingSlots) }
    val settledMiss = settled != null && settled.authoritative && !settled.satisfies(missingSlots)
    val awaitingProbe = missingSlots.isNotEmpty() && settled?.satisfies(missingSlots) != true
    val shouldDiscard = sourceState == ForwardMediaSourceState.Invalid || settledMiss
    LaunchedEffect(request.requestId, shouldDiscard) {
        if (shouldDiscard) {
            restoration.dismiss()
            appState.forwardRequestPersistence.discard(request.requestId)
            appState.presentTransient(R.string.forward_restore_discarded)
        }
    }
    if (!shouldDiscard) {
        ForwardMessageSheet(
            appState = appState,
            payloads = request.payloads,
            sourceAccountRef = request.sourceAccountRef,
            originGroupIdHex = request.originGroupIdHex,
            onDismiss = restoration::dismiss,
            restoredRequest = request,
            confirmEnabled = sourceState == ForwardMediaSourceState.Valid && !awaitingProbe,
            canSubmit = { canSubmitRestoredForward(appState, controller, request, mediaPayloads, probeVerdict) },
        )
    }
}

/** Revalidates live owner, authoritative media state and settled local bytes when confirming a restored picker. */
private fun canSubmitRestoredForward(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
    mediaPayloads: List<ForwardMessagePayload.Media>,
    probeVerdict: RestoredProbeVerdict?,
): Boolean {
    val account = appState.activeAccountRef
    val ownerMatches = account != null && account == request.sourceAccountRef
    val generation = appState.runtimeGeneration
    val liveRevision = appState.mediaCacheRevision.value
    val sourceValid = restoredMediaSourceState(controller, mediaPayloads) == ForwardMediaSourceState.Valid
    return ownerMatches &&
        sourceValid &&
        mediaPayloads.all { media ->
            media.localForwardSlots().all { slot ->
                controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex) ||
                    probeVerdict?.authorizes(account, generation, liveRevision, slot) == true
            }
        }
}
