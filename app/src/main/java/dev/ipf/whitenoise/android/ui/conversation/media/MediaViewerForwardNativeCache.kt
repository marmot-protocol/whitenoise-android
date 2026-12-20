package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndicesWithStatus
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import kotlinx.coroutines.delay

/** Remembers a viewer-scoped native-retained forward availability cache bound to [controller]. */
@Composable
internal fun rememberMediaViewerForwardNativeCache(controller: ConversationController): MediaViewerForwardNativeCache {
    val cache = remember(controller) { MediaViewerForwardNativeCache(controller) }
    DisposableEffect(cache) {
        onDispose { cache.clear() }
    }
    return cache
}

/** Identifies one native-probe query by owner identity, cache revision and host-missing attachment indices. */
private data class NativeProbeKey(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val revision: Long,
    val missing: List<Int>,
)

/** Snapshot of one settled native probe for a viewer message; non-authoritative misses retry on reopen. */
private data class NativeProbeEntry(
    val key: NativeProbeKey,
    val available: Set<Int>,
    val authoritative: Boolean,
)

/**
 * Caches off-main MarmotKit retained-attachment probes per viewer message keyed by owner, runtime generation and
 * media cache revision. All read helpers are pure and fail closed until [ObserveProbe] settles for the key.
 */
internal class MediaViewerForwardNativeCache(
    private val controller: ConversationController,
) {
    private val resolvedByMessage = mutableStateMapOf<String, NativeProbeEntry>()
    private val activeMountCounts = mutableMapOf<String, Int>()

    /** Locator-less attachment indices on [item] currently absent from Android's host caches. */
    fun missingHostIndicesFor(item: TimelineMessage): List<Int> {
        val messageIdHex = item.record.messageIdHex
        return controller.forwardLocalCandidateIndices(item).filterNot { index ->
            controller.hasCachedAttachment(messageIdHex, index)
        }
    }

    /**
     * Pure read returning host-cached plus settled native-retained indices for [candidateIndices] at the exact
     * `(accountRef, runtimeGeneration, revision)` key. Never launches side effects during composition or clicks.
     */
    fun cachedIndicesFor(
        messageIdHex: String,
        candidateIndices: List<Int>,
        accountRef: String?,
        runtimeGeneration: Int,
        revision: Long,
    ): Set<Int> {
        if (candidateIndices.isEmpty()) return emptySet()
        val hostCached =
            candidateIndices.filterTo(mutableSetOf()) { index ->
                controller.hasCachedAttachment(messageIdHex, index)
            }
        val missing = candidateIndices.filterNot(hostCached::contains)
        val probed =
            if (missing.isEmpty()) {
                null
            } else {
                val key = NativeProbeKey(accountRef, runtimeGeneration, revision, missing)
                resolvedByMessage[messageIdHex]?.takeIf { it.key == key && it.authoritative }
            }
        return if (probed != null) hostCached + probed.available else hostCached
    }

    /** True while [item] has host-missing locator-less slots whose probe is in flight or indeterminate. */
    fun isProbePending(
        item: TimelineMessage?,
        accountRef: String?,
        runtimeGeneration: Int,
        revision: Long,
    ): Boolean {
        val missing = if (item != null && accountRef != null) missingHostIndicesFor(item) else emptyList()
        if (missing.isEmpty()) return false
        val key = NativeProbeKey(accountRef, runtimeGeneration, revision, missing)
        val entry = resolvedByMessage[requireNotNull(item).record.messageIdHex]
        return entry == null || entry.key != key || (!entry.authoritative && !entry.available.containsAll(missing))
    }

    /** Re-verifies native-only slots off-main right before forward submission, revoking cached verdicts if evicted. */
    suspend fun verifyFreshForSubmit(
        item: TimelineMessage?,
        accountRef: String?,
        runtimeGeneration: Int,
    ): Boolean {
        val missing = if (item != null && accountRef != null) missingHostIndicesFor(item) else null
        return when {
            missing == null -> false
            missing.isEmpty() -> true
            else -> {
                val messageIdHex = requireNotNull(item).record.messageIdHex
                val revision = controller.appState.mediaCacheRevision.value
                val key = NativeProbeKey(accountRef, runtimeGeneration, revision, missing)
                val sameContext = {
                    controller.appState.activeAccountRef == accountRef &&
                        controller.appState.runtimeGeneration == runtimeGeneration &&
                        controller.appState.mediaCacheRevision.value == revision
                }
                val outcome = probeWithRetry(messageIdHex, key, sameContext)
                if (sameContext()) {
                    resolvedByMessage[messageIdHex] = NativeProbeEntry(key, outcome.available, outcome.authoritative)
                    outcome.authoritative && outcome.available.containsAll(missing)
                } else {
                    false
                }
            }
        }
    }

    /**
     * Runs lifecycle-bound off-main native probing for [item] with bounded retry on indeterminate errors and
     * periodic freshness re-checks while mounted so hourly Keep media eviction revokes eligibility without
     * unmounting or bumping Android's host cache revision.
     */
    @Composable
    @Suppress("FunctionNaming")
    fun ObserveProbe(
        item: TimelineMessage?,
        accountRef: String?,
        runtimeGeneration: Int,
        revision: Long,
    ) {
        if (item == null || accountRef == null) return
        val freshnessIntervalMs = LocalForwardNativeFreshnessIntervalMs.current
        val messageIdHex = item.record.messageIdHex
        DisposableEffect(messageIdHex) {
            activeMountCounts[messageIdHex] = (activeMountCounts[messageIdHex] ?: 0) + 1
            onDispose {
                val remaining = (activeMountCounts[messageIdHex] ?: 1) - 1
                if (remaining <= 0) {
                    activeMountCounts.remove(messageIdHex)
                    resolvedByMessage.remove(messageIdHex)
                } else {
                    activeMountCounts[messageIdHex] = remaining
                }
            }
        }
        val missing = missingHostIndicesFor(item)
        if (missing.isEmpty()) return
        val key = NativeProbeKey(accountRef, runtimeGeneration, revision, missing)
        LaunchedEffect(messageIdHex, key, freshnessIntervalMs) {
            runViewerProbeLifecycle(messageIdHex, key, freshnessIntervalMs)
        }
    }

    /** Probes initial native availability for [key] and periodically refreshes positive verdicts while mounted. */
    private suspend fun runViewerProbeLifecycle(
        messageIdHex: String,
        key: NativeProbeKey,
        freshnessIntervalMs: Long,
    ) {
        val sameContext = {
            controller.appState.activeAccountRef == key.accountRef &&
                controller.appState.runtimeGeneration == key.runtimeGeneration &&
                controller.appState.mediaCacheRevision.value == key.revision
        }
        var outcome = probeWithRetry(messageIdHex, key, sameContext)
        if (!sameContext()) return
        resolvedByMessage[messageIdHex] = NativeProbeEntry(key, outcome.available, outcome.authoritative)
        var keepRefreshing = (outcome.available.isNotEmpty() || !outcome.authoritative) && freshnessIntervalMs > 0L
        while (keepRefreshing) {
            delay(freshnessIntervalMs)
            if (sameContext()) {
                outcome = probeWithRetry(messageIdHex, key, sameContext)
                if (sameContext()) {
                    resolvedByMessage[messageIdHex] = NativeProbeEntry(key, outcome.available, outcome.authoritative)
                    keepRefreshing = outcome.available.isNotEmpty() || !outcome.authoritative
                } else {
                    keepRefreshing = false
                }
            } else {
                keepRefreshing = false
            }
        }
    }

    /** Retries an indeterminate viewer native probe with bounded backoff while owner and cache revision hold. */
    private suspend fun probeWithRetry(
        messageIdHex: String,
        key: NativeProbeKey,
        sameContext: () -> Boolean,
    ): dev.ipf.whitenoise.android.state.ForwardLocalProbeOutcome {
        var outcome = controller.resolveLocalForwardAttachmentIndicesWithStatus(messageIdHex, key.missing)
        var attempt = 0
        while (
            !outcome.authoritative &&
            !outcome.available.containsAll(key.missing) &&
            attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
        ) {
            delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
            if (!sameContext()) break
            outcome = controller.resolveLocalForwardAttachmentIndicesWithStatus(messageIdHex, key.missing)
            attempt++
        }
        return outcome
    }

    /** Clears settled probe verdicts when the viewer's controller leaves composition. */
    fun clear() {
        activeMountCounts.clear()
        resolvedByMessage.clear()
    }
}

/** Computes prospective viewer eligibility assuming every locator-less attachment slot is locally present. */
internal fun prospectiveViewerForwardEligibility(
    page: MediaViewerPage?,
    item: TimelineMessage?,
    owner: ConversationMediaViewerOwner,
    controller: ConversationController,
    atSeconds: ULong,
): ForwardEligibility? {
    if (page == null || item == null) return null
    val allLocal = controller.forwardLocalCandidateIndices(item).toSet()
    return viewerForwardEligibilityWithCache(page, item, owner, controller, atSeconds, allLocal)
}

/**
 * Keeps an active viewer forward picker visible while a same-source native re-probe settles after a cache trim,
 * disabling confirmation until settled, revalidating live state on submission, and discarding immediately if the
 * source message, caption, expiry or owner changed.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun MediaViewerForwardRequestHost(
    appState: WhiteNoiseAppState,
    owner: ConversationMediaViewerOwner,
    activeRequest: PendingForwardRequest?,
    requestedItem: TimelineMessage?,
    settledEligibility: ForwardEligibility?,
    prospectiveEligibility: ForwardEligibility?,
    nativeCache: MediaViewerForwardNativeCache,
    revision: Long,
    canSubmit: () -> Boolean,
    onDiscard: () -> Unit,
    sourceActionsRestricted: () -> Boolean = { false },
) {
    if (activeRequest == null) return
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    nativeCache.ObserveProbe(requestedItem, account, generation, revision)
    val settledPayload = (settledEligibility as? ForwardEligibility.Eligible)?.payload
    val prospectivePayload = (prospectiveEligibility as? ForwardEligibility.Eligible)?.payload
    val expectedPayload = activeRequest.payloads.singleOrNull()
    val awaitingProbe =
        expectedPayload != null &&
            prospectivePayload == expectedPayload &&
            nativeCache.isProbePending(requestedItem, account, generation, revision)
    val requestValid = expectedPayload != null && (settledPayload == expectedPayload || awaitingProbe)
    LaunchedEffect(activeRequest.requestId, requestValid) {
        if (!requestValid) {
            appState.forwardRequestPersistence.discard(activeRequest.requestId)
            onDiscard()
        }
    }
    if (requestValid) {
        val verifySubmit: (suspend () -> Boolean)? =
            if (requestedItem != null && nativeCache.missingHostIndicesFor(requestedItem).isNotEmpty()) {
                { nativeCache.verifyFreshForSubmit(requestedItem, account, generation) }
            } else {
                null
            }
        ForwardMessageSheet(
            appState = appState,
            payloads = activeRequest.payloads,
            sourceAccountRef = owner.accountRef,
            originGroupIdHex = owner.conversationId,
            newRequestId = activeRequest.requestId,
            confirmEnabled = !awaitingProbe,
            canSubmit = canSubmit,
            verifySubmit = verifySubmit,
            sourceActionsRestricted = sourceActionsRestricted,
            onDismiss = onDiscard,
        )
    }
}
