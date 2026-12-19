package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndicesWithStatus
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet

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
                resolvedByMessage[messageIdHex]?.takeIf { it.key == key }
            }
        return if (probed != null) hostCached + probed.available else hostCached
    }

    /** True while [item] has host-missing locator-less slots whose probe for the exact key has not settled. */
    fun isProbePending(
        item: TimelineMessage?,
        accountRef: String?,
        runtimeGeneration: Int,
        revision: Long,
    ): Boolean {
        val missing = if (item != null && accountRef != null) missingHostIndicesFor(item) else emptyList()
        if (missing.isEmpty()) return false
        val key = NativeProbeKey(accountRef, runtimeGeneration, revision, missing)
        return resolvedByMessage[requireNotNull(item).record.messageIdHex]?.key != key
    }

    /**
     * Runs one lifecycle-bound off-main native probe for [item] while any viewer or forward surface is observing
     * [item]. When all surfaces for [item] leave composition, its cached entry is dropped so reopening after
     * native-only acquisition, hourly Keep media eviction, or a transient failure always re-probes fresh.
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
        LaunchedEffect(messageIdHex, key) {
            val existing = resolvedByMessage[messageIdHex]
            val completeHit =
                existing != null &&
                    existing.key == key &&
                    existing.authoritative &&
                    existing.available.containsAll(key.missing)
            if (completeHit) return@LaunchedEffect
            val outcome = controller.resolveLocalForwardAttachmentIndicesWithStatus(messageIdHex, key.missing)
            val sameContext =
                controller.appState.activeAccountRef == accountRef &&
                    controller.appState.runtimeGeneration == runtimeGeneration &&
                    controller.appState.mediaCacheRevision.value == revision
            if (sameContext) {
                resolvedByMessage[messageIdHex] =
                    NativeProbeEntry(key, outcome.available, outcome.authoritative)
            }
        }
    }

    /** Clears settled probe verdicts when the viewer's controller leaves composition. */
    fun clear() {
        activeMountCounts.clear()
        resolvedByMessage.clear()
    }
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
        ForwardMessageSheet(
            appState = appState,
            payloads = activeRequest.payloads,
            sourceAccountRef = owner.accountRef,
            originGroupIdHex = owner.conversationId,
            newRequestId = activeRequest.requestId,
            confirmEnabled = !awaitingProbe,
            canSubmit = canSubmit,
            onDismiss = onDiscard,
        )
    }
}
