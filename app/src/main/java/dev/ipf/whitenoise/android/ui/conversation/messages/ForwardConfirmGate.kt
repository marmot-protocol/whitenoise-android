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
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isLiveMediaForwardPayloadUnchanged
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentSlotsWithStatus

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
    val openPayload = forwardSnapshot?.takeIf { it is ForwardMessagePayload.Text || livePayload == it }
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
                (!isReprobing.value && openPayload != null && resolvePayload() == openPayload)
        },
    )
}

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
}

/**
 * Validates restored media forward requests against live controller state and off-main native availability before
 * allowing confirmation, discarding the persisted request if source media changed or lost local bytes.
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
    val missingSlots =
        mediaPayloads
            .flatMap { it.localForwardSlots() }
            .distinct()
            .filterNot { controller.hasCachedAttachment(it.messageIdHex, it.attachmentIndex) }
    var probeVerdict by remember(request.requestId) { mutableStateOf<RestoredProbeVerdict?>(null) }
    LaunchedEffect(request.requestId, account, generation, mediaCacheRevision, missingSlots) {
        if (missingSlots.isEmpty()) return@LaunchedEffect
        val outcome = controller.resolveLocalForwardAttachmentSlotsWithStatus(missingSlots)
        if (appState.activeAccountRef == account && appState.runtimeGeneration == generation) {
            probeVerdict =
                RestoredProbeVerdict(
                    account,
                    generation,
                    mediaCacheRevision,
                    missingSlots,
                    outcome.available,
                    outcome.authoritative,
                )
        }
    }
    val settled = probeVerdict?.takeIf { it.matches(account, generation, mediaCacheRevision, missingSlots) }
    val nonCacheValid = mediaPayloads.all { controller.isLiveMediaForwardPayloadUnchanged(it) }
    val awaitingProbe = missingSlots.isNotEmpty() && settled == null
    val bytesAvailable = missingSlots.isEmpty() || settled?.satisfies(missingSlots) == true
    val shouldDiscard = !nonCacheValid || (!awaitingProbe && !bytesAvailable)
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
            confirmEnabled = !awaitingProbe,
            canSubmit = { canSubmitRestoredForward(appState, controller, request, mediaPayloads, probeVerdict) },
        )
    }
}

/** Revalidates live owner, media metadata and settled local bytes when confirming a restored forward picker. */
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
    return ownerMatches &&
        mediaPayloads.all { media ->
            controller.isLiveMediaForwardPayloadUnchanged(media) &&
                media.localForwardSlots().all { slot ->
                    controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex) ||
                        probeVerdict?.authorizes(account, generation, liveRevision, slot) == true
                }
        }
}
