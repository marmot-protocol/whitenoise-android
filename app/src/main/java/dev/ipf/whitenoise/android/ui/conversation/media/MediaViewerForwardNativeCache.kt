package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitNextForwardFreshnessCheck
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.forwardNativeOnlyCandidateIndices
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndicesWithStatus
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import kotlinx.coroutines.delay

/** The viewer forwards a complete native source message, never a renumbered subset of its album. */
@Suppress("LongParameterList")
internal fun mediaViewerForwardEligibility(
    page: MediaViewerPage,
    item: TimelineMessage,
    references: List<MediaAttachmentReferenceFfi>,
    available: Boolean,
    cachedAttachmentIndices: Set<Int>,
    nowSeconds: ULong,
    editedText: String? = null,
): ForwardEligibility? =
    mediaViewerForwardEligibility(
        page = page,
        item = item,
        attachments = MessageAttachmentSet.of(references),
        available = available,
        cachedAttachmentIndices = cachedAttachmentIndices,
        retainedLocalOnlyIndices = emptySet(),
        nowSeconds = nowSeconds,
        editedText = editedText,
    )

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
    private val probeSeqByMessage = mutableMapOf<String, Long>()
    private var nextProbeSeq = 0L

    /** Locator-less and rejected local-only attachment indices on [item] requiring native verification. */
    fun missingHostIndicesFor(item: TimelineMessage): List<Int> {
        val messageIdHex = item.record.messageIdHex
        val nativeOnly = controller.forwardNativeOnlyCandidateIndices(item)
        return controller.forwardLocalCandidateIndices(item).filter { index ->
            index in nativeOnly || !controller.hasCachedAttachment(messageIdHex, index)
        }
    }

    /**
     * Pure read returning host-cached plus settled native-retained indices for [candidateIndices] at the exact
     * `(accountRef, runtimeGeneration, revision)` key. Never launches side effects during composition or clicks.
     */
    @Suppress("LongParameterList")
    fun cachedIndicesFor(
        messageIdHex: String,
        candidateIndices: List<Int>,
        accountRef: String?,
        runtimeGeneration: Int,
        revision: Long,
        nativeOnlyIndices: Set<Int> = emptySet(),
    ): Set<Int> {
        if (candidateIndices.isEmpty()) return emptySet()
        val hostCached =
            candidateIndices.filterTo(mutableSetOf()) { index ->
                index !in nativeOnlyIndices && controller.hasCachedAttachment(messageIdHex, index)
            }
        val missing = candidateIndices.filter { it in nativeOnlyIndices || it !in hostCached }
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
                val nativeOnly = controller.forwardNativeOnlyCandidateIndices(item)
                val revision = controller.appState.mediaCacheRevision.value
                val key = NativeProbeKey(accountRef, runtimeGeneration, revision, missing)
                val sameContext = {
                    controller.appState.activeAccountRef == accountRef &&
                        controller.appState.runtimeGeneration == runtimeGeneration &&
                        controller.appState.mediaCacheRevision.value == revision
                }
                val seq = ++nextProbeSeq
                val outcome = probeWithRetry(messageIdHex, key, nativeOnly, sameContext)
                if (sameContext()) {
                    publishProbeOutcome(messageIdHex, seq, key, outcome)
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
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val messageIdHex = item.record.messageIdHex
        DisposableEffect(messageIdHex) {
            activeMountCounts[messageIdHex] = (activeMountCounts[messageIdHex] ?: 0) + 1
            onDispose {
                val remaining = (activeMountCounts[messageIdHex] ?: 1) - 1
                if (remaining <= 0) {
                    activeMountCounts.remove(messageIdHex)
                    resolvedByMessage.remove(messageIdHex)
                    probeSeqByMessage.remove(messageIdHex)
                } else {
                    activeMountCounts[messageIdHex] = remaining
                }
            }
        }
        val nativeOnly = controller.forwardNativeOnlyCandidateIndices(item)
        val missing = missingHostIndicesFor(item)
        if (missing.isEmpty()) return
        val key = NativeProbeKey(accountRef, runtimeGeneration, revision, missing)
        LaunchedEffect(messageIdHex, key, nativeOnly, freshnessIntervalMs, lifecycle) {
            runViewerProbeLifecycle(messageIdHex, key, nativeOnly, freshnessIntervalMs, lifecycle)
        }
    }

    /** Probes initial native availability for [key] and periodically refreshes positive verdicts while mounted. */
    private suspend fun runViewerProbeLifecycle(
        messageIdHex: String,
        key: NativeProbeKey,
        nativeOnly: Set<Int>,
        freshnessIntervalMs: Long,
        lifecycle: Lifecycle,
    ) {
        val sameContext = {
            controller.appState.activeAccountRef == key.accountRef &&
                controller.appState.runtimeGeneration == key.runtimeGeneration &&
                controller.appState.mediaCacheRevision.value == key.revision
        }
        val initialSeq = ++nextProbeSeq
        val initialOutcome = probeWithRetry(messageIdHex, key, nativeOnly, sameContext)
        if (!sameContext()) return
        publishProbeOutcome(messageIdHex, initialSeq, key, initialOutcome)
        var keepRefreshing = freshnessIntervalMs > 0L
        while (keepRefreshing) {
            awaitNextForwardFreshnessCheck(freshnessIntervalMs, lifecycle)
            if (sameContext()) {
                val seq = ++nextProbeSeq
                val outcome = probeWithRetry(messageIdHex, key, nativeOnly, sameContext)
                if (sameContext()) {
                    publishProbeOutcome(messageIdHex, seq, key, outcome)
                    keepRefreshing = freshnessIntervalMs > 0L
                } else {
                    keepRefreshing = false
                }
            } else {
                keepRefreshing = false
            }
        }
    }

    /** Publishes [outcome] only when no newer probe for [messageIdHex] has already settled. */
    private fun publishProbeOutcome(
        messageIdHex: String,
        seq: Long,
        key: NativeProbeKey,
        outcome: dev.ipf.whitenoise.android.state.ForwardLocalProbeOutcome,
    ) {
        val currentSeq = probeSeqByMessage[messageIdHex] ?: 0L
        if (seq >= currentSeq) {
            probeSeqByMessage[messageIdHex] = seq
            resolvedByMessage[messageIdHex] = NativeProbeEntry(key, outcome.available, outcome.authoritative)
        }
    }

    /** Retries an indeterminate viewer native probe with bounded backoff while owner and cache revision hold. */
    private suspend fun probeWithRetry(
        messageIdHex: String,
        key: NativeProbeKey,
        nativeOnly: Set<Int>,
        sameContext: () -> Boolean,
    ): dev.ipf.whitenoise.android.state.ForwardLocalProbeOutcome {
        var outcome = controller.resolveLocalForwardAttachmentIndicesWithStatus(messageIdHex, key.missing, nativeOnly)
        var attempt = 0
        while (
            !outcome.authoritative &&
            !outcome.available.containsAll(key.missing) &&
            attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
        ) {
            delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
            if (!sameContext()) break
            outcome = controller.resolveLocalForwardAttachmentIndicesWithStatus(messageIdHex, key.missing, nativeOnly)
            attempt++
        }
        return outcome
    }

    /** Clears settled probe verdicts when the viewer's controller leaves composition. */
    fun clear() {
        activeMountCounts.clear()
        resolvedByMessage.clear()
        probeSeqByMessage.clear()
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
    val nativeOnly = controller.forwardNativeOnlyCandidateIndices(item)
    return viewerForwardEligibilityWithCache(page, item, owner, controller, atSeconds, allLocal, nativeOnly)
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
