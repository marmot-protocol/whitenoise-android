package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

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
    // Text is self-contained; a media snapshot still needs its live source.
    val openPayload = forwardSnapshot?.takeIf { it is ForwardMessagePayload.Text || livePayload != null }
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
