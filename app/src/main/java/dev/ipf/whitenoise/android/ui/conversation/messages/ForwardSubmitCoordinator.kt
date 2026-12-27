package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.core.isSourceExpiredAt
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_NATIVE_FRESHNESS_INTERVAL_MS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.nativeOnlyForwardSlots
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Freshness re-probe interval for mounted native-only forward verdicts (e.g. MDK hourly Keep media cleanup). */
internal val LocalForwardNativeFreshnessIntervalMs = compositionLocalOf { FORWARD_NATIVE_FRESHNESS_INTERVAL_MS }

/** True when any payload in [payloads] currently relies on native-retained bytes absent from host caches. */
internal fun payloadsNeedNativeSubmitVerification(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
): Boolean =
    payloads.any { payload ->
        val media = payload as? ForwardMessagePayload.Media ?: return@any false
        val nativeOnly = media.nativeOnlyForwardSlots()
        media.localForwardSlots().any { slot ->
            slot in nativeOnly || !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
        }
    }

/**
 * Coordinates forward confirmation for [ForwardMessageSheet]. Text, locator-backed and host-cached forwards stay
 * synchronous; native-only locator-less forwards verify live availability off-main before starting transport.
 */
internal class ForwardSheetSubmitCoordinator(
    private val scope: CoroutineScope,
    private val appState: WhiteNoiseAppState,
    private val requestId: String,
    private val sourceAccountRef: String?,
    private val payloads: List<ForwardMessagePayload>,
    internal var canSubmit: () -> Boolean,
    internal var verifySubmit: (suspend () -> Boolean)?,
    internal var onDismiss: () -> Unit,
) {
    var verifying by mutableStateOf(false)
        private set

    @get:StringRes
    var startFailure by mutableStateOf<Int?>(null)
        private set

    private var verifyJob: Job? = null
    private var dismissStarted = false
    private var submissionToken = 0L
    private var inFlightSelection: Pair<String, List<String>>? = null
    private var failedSelection: Pair<String, List<String>>? = null

    /** Starts forwarding immediately when no off-main verification is required, or verifies live state first. */
    fun onForward(
        destinationAccountRef: String,
        targetGroupIds: List<String>,
        targetTitles: Map<String, String>,
    ): Boolean {
        val verifier = verifySubmit
        return when {
            dismissStarted || verifying || sourceAccountRef == null -> false
            sourceExpired() -> {
                // Any picker, restored or open, refuses a source past its disappearing deadline and says why (#6383).
                startFailure = R.string.forward_failed_expired
                failedSelection = destinationAccountRef to targetGroupIds
                false
            }
            !canSubmit() -> false
            verifier == null -> {
                startFailure = null
                failedSelection = null
                startForward(destinationAccountRef, targetGroupIds, targetTitles).also { started ->
                    if (started) appState.forwardRequestPersistence.discard(requestId)
                }
            }
            else -> {
                launchVerifiedForward(verifier, destinationAccountRef, targetGroupIds, targetTitles)
                true
            }
        }
    }

    /** Verifies native/off-window eligibility off-main while keeping the picker visible until acceptance succeeds. */
    private fun launchVerifiedForward(
        verifier: suspend () -> Boolean,
        destinationAccountRef: String,
        targetGroupIds: List<String>,
        targetTitles: Map<String, String>,
    ) {
        val token = ++submissionToken
        val selection = destinationAccountRef to targetGroupIds
        inFlightSelection = selection
        startFailure = null
        failedSelection = null
        verifying = true
        verifyJob?.cancel()
        verifyJob =
            scope.launch {
                try {
                    val verified = runCatchingCancellable { verifier() }.getOrDefault(false)
                    val stillActive = !dismissStarted && token == submissionToken
                    if (stillActive && verified && submittable()) {
                        val started = startForward(destinationAccountRef, targetGroupIds, targetTitles)
                        if (started) {
                            appState.forwardRequestPersistence.discard(requestId)
                            onDismiss()
                        } else {
                            if (startFailure == null) startFailure = R.string.forward_start_failed
                            failedSelection = selection
                        }
                    }
                } finally {
                    if (token == submissionToken) {
                        verifying = false
                        inFlightSelection = null
                    }
                }
            }
    }

    /** True once any payload's source has reached its disappearing deadline, so it must not be forwarded (#6383). */
    private fun sourceExpired(): Boolean = payloads.any { it.isSourceExpiredAt(forwardEpochSecondsNow()) }

    /** True when no source has expired and the host's own checks still pass. */
    private fun submittable(): Boolean = !sourceExpired() && canSubmit()

    /** Synchronously invalidates and cancels in-flight verification the moment picker dismissal begins. */
    fun onDismissStart() {
        dismissStarted = true
        submissionToken += 1L
        cancel()
    }

    /** Synchronously cancels in-flight verification the instant recipient or account selection is mutated. */
    fun onSelectionMutated() {
        if (verifying) {
            submissionToken += 1L
            cancel()
        }
        if (startFailure != null) {
            startFailure = null
            failedSelection = null
        }
    }

    /** Cancels in-flight verification if destination account or recipients change before submission completes. */
    fun onPickerSelectionChanged(
        destinationAccountRef: String?,
        selectedGroupIds: List<String>,
        originGroupIdHex: String,
    ) {
        val normalized = destinationAccountRef to forwardRecipientGroupIds(selectedGroupIds, originGroupIdHex)
        if (verifying && inFlightSelection != null && normalized != inFlightSelection) {
            submissionToken += 1L
            cancel()
        }
        if (startFailure != null && normalized != failedSelection) {
            startFailure = null
            failedSelection = null
        }
    }

    /** Cancels any in-flight verification, discards persistence and dismisses when Back or Close is pressed. */
    fun onPickerDismiss() {
        onDismissStart()
        appState.forwardRequestPersistence.discard(requestId)
        onDismiss()
    }

    /** Cancels any in-flight pre-submit native verification when the sheet leaves composition. */
    fun cancel() {
        verifyJob?.cancel()
        verifyJob = null
        verifying = false
        inFlightSelection = null
    }

    /** Hands validated payloads to the app-owned forwarding coordinator for [destinationAccountRef]. */
    private fun startForward(
        destinationAccountRef: String,
        targetGroupIds: List<String>,
        targetTitles: Map<String, String>,
    ): Boolean {
        val source = sourceAccountRef ?: return false
        return appState.forwarding.start(
            targetGroupIds = targetGroupIds,
            messages = payloads,
            sourceAccountRef = source,
            destinationAccountRef = destinationAccountRef,
            targetTitles = targetTitles,
            onSecretRefused = {
                startFailure = R.string.forward_private_key_blocked
                failedSelection = destinationAccountRef to targetGroupIds
            },
        )
    }
}

/**
 * Remembers a [ForwardSheetSubmitCoordinator] keyed strictly on stable sheet identity so parent recompositions
 * keep fresh callbacks without recreating the coordinator or cancelling an in-flight verification job.
 */
@Composable
@Suppress("LongParameterList")
internal fun rememberForwardSheetSubmitCoordinator(
    appState: WhiteNoiseAppState,
    requestId: String,
    sourceAccountRef: String?,
    payloads: List<ForwardMessagePayload>,
    canSubmit: () -> Boolean,
    verifySubmit: (suspend () -> Boolean)?,
    onDismiss: () -> Unit,
): ForwardSheetSubmitCoordinator {
    val scope = rememberCoroutineScope()
    val coordinator =
        remember(scope, appState, requestId, sourceAccountRef, payloads) {
            ForwardSheetSubmitCoordinator(
                scope = scope,
                appState = appState,
                requestId = requestId,
                sourceAccountRef = sourceAccountRef,
                payloads = payloads,
                canSubmit = canSubmit,
                verifySubmit = verifySubmit,
                onDismiss = onDismiss,
            )
        }
    coordinator.canSubmit = canSubmit
    coordinator.verifySubmit = verifySubmit
    coordinator.onDismiss = onDismiss
    DisposableEffect(coordinator) {
        onDispose { coordinator.cancel() }
    }
    return coordinator
}

/** Synchronously cancels in-flight verification before opening the destination-account selector sheet. */
internal fun openForwardAccountSheet(
    onSelectionMutated: () -> Unit,
    open: () -> Unit,
) {
    onSelectionMutated()
    open()
}
