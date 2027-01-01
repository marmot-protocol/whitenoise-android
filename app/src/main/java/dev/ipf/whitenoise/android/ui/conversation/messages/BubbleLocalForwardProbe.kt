@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.MutableState
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardLocalProbeOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitNextForwardFreshnessCheck
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndicesWithStatus
import kotlinx.coroutines.delay

/** Settled native probe verdict scoped to one account, runtime generation and media cache revision. */
internal data class BubbleNativeProbeVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val revision: Long,
    val available: Set<Int>,
    val authoritative: Boolean,
)

/**
 * Probes one cache revision for a bubble's locator-less attachments with bounded retry on indeterminate native
 * failures and periodic freshness checks while mounted so hourly Keep media eviction revokes eligibility.
 */
@Suppress("LongParameterList")
internal suspend fun probeBubbleLocalForwardRevision(
    messageId: String,
    cacheOnlyIndices: List<Int>,
    nativeOnlyIndices: Set<Int>,
    revision: Long,
    freshnessIntervalMs: Long,
    lifecycle: Lifecycle,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    readHostCache: () -> Set<Int>,
    cachedSources: MutableState<Set<Int>>,
    probedNative: MutableState<BubbleNativeProbeVerdict?>,
    isProbing: MutableState<Boolean>,
) {
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val hostCached = readHostCache()
    val missing = cacheOnlyIndices.filter { it in nativeOnlyIndices || it !in hostCached }
    if (missing.isEmpty()) {
        isProbing.value = false
        probedNative.value = BubbleNativeProbeVerdict(account, generation, revision, emptySet(), authoritative = true)
        cachedSources.value = hostCached
        return
    }
    seedBubbleProvisionalSources(account, generation, controller, hostCached, cachedSources, probedNative)
    isProbing.value = true
    val sameContext = {
        appState.activeAccountRef == account &&
            appState.runtimeGeneration == generation &&
            appState.mediaCacheRevision.value == revision
    }
    val outcome =
        try {
            probeBubbleWithBoundedRetry(controller, messageId, missing, nativeOnlyIndices, sameContext)
        } finally {
            isProbing.value = false
        }
    if (!sameContext()) {
        probedNative.value = null
        cachedSources.value = emptySet()
        return
    }
    applyBubbleProbeOutcome(
        account,
        generation,
        revision,
        outcome,
        readHostCache,
        cachedSources,
        probedNative,
        isProbing,
    )
    refreshMountedBubbleNativeVerdict(
        messageId,
        cacheOnlyIndices,
        nativeOnlyIndices,
        account,
        generation,
        revision,
        freshnessIntervalMs,
        lifecycle,
        controller,
        readHostCache,
        cachedSources,
        probedNative,
        isProbing,
        sameContext,
    )
}

/** Keeps prior same-owner host/native availability provisionally while a replacement probe is in flight. */
@Suppress("LongParameterList")
private fun seedBubbleProvisionalSources(
    account: String?,
    generation: Int,
    controller: ConversationController,
    hostCached: Set<Int>,
    cachedSources: MutableState<Set<Int>>,
    probedNative: MutableState<BubbleNativeProbeVerdict?>,
) {
    val previous = probedNative.value
    val sameOwnerAsPrevious =
        (previous != null && previous.accountRef == account && previous.runtimeGeneration == generation) ||
            (previous == null && cachedSources.value.isNotEmpty() && controller.boundAccountRef == account)
    if (!sameOwnerAsPrevious) {
        cachedSources.value = hostCached
    } else if (hostCached.isNotEmpty()) {
        cachedSources.value = cachedSources.value + hostCached
    }
}

/** Periodically re-probes mounted native-only bubble hits so hourly Keep media eviction revokes eligibility. */
@Suppress("LongParameterList")
private suspend fun refreshMountedBubbleNativeVerdict(
    messageId: String,
    cacheOnlyIndices: List<Int>,
    nativeOnlyIndices: Set<Int>,
    account: String?,
    generation: Int,
    revision: Long,
    freshnessIntervalMs: Long,
    lifecycle: Lifecycle,
    controller: ConversationController,
    readHostCache: () -> Set<Int>,
    cachedSources: MutableState<Set<Int>>,
    probedNative: MutableState<BubbleNativeProbeVerdict?>,
    isProbing: MutableState<Boolean>,
    sameContext: () -> Boolean,
) {
    var keepRefreshing = freshnessIntervalMs > 0L
    while (keepRefreshing) {
        awaitNextForwardFreshnessCheck(freshnessIntervalMs, lifecycle)
        val currentMissing =
            if (sameContext()) {
                val host = readHostCache()
                cacheOnlyIndices.filter { it in nativeOnlyIndices || it !in host }
            } else {
                emptyList()
            }
        if (currentMissing.isEmpty()) {
            keepRefreshing = false
        } else {
            val outcome =
                probeBubbleWithBoundedRetry(controller, messageId, currentMissing, nativeOnlyIndices, sameContext)
            if (sameContext()) {
                applyBubbleProbeOutcome(
                    account,
                    generation,
                    revision,
                    outcome,
                    readHostCache,
                    cachedSources,
                    probedNative,
                    isProbing,
                )
                keepRefreshing = freshnessIntervalMs > 0L
            } else {
                keepRefreshing = false
            }
        }
    }
}

/** Retries an indeterminate bubble native probe with bounded backoff while the same owner and revision hold. */
private suspend fun probeBubbleWithBoundedRetry(
    controller: ConversationController,
    messageId: String,
    missing: List<Int>,
    nativeOnlyIndices: Set<Int>,
    sameContext: () -> Boolean,
): ForwardLocalProbeOutcome {
    var outcome = controller.resolveLocalForwardAttachmentIndicesWithStatus(messageId, missing, nativeOnlyIndices)
    var attempt = 0
    while (
        !outcome.authoritative &&
        !outcome.available.containsAll(missing) &&
        attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
    ) {
        delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
        if (!sameContext()) break
        outcome = controller.resolveLocalForwardAttachmentIndicesWithStatus(messageId, missing, nativeOnlyIndices)
        attempt++
    }
    return outcome
}

/** Applies a settled or indeterminate bubble probe outcome without dropping open picker state on transient errors. */
@Suppress("LongParameterList")
private fun applyBubbleProbeOutcome(
    account: String?,
    generation: Int,
    revision: Long,
    outcome: ForwardLocalProbeOutcome,
    readHostCache: () -> Set<Int>,
    cachedSources: MutableState<Set<Int>>,
    probedNative: MutableState<BubbleNativeProbeVerdict?>,
    isProbing: MutableState<Boolean>,
) {
    probedNative.value =
        BubbleNativeProbeVerdict(account, generation, revision, outcome.available, outcome.authoritative)
    if (outcome.authoritative) {
        cachedSources.value = readHostCache() + outcome.available
        isProbing.value = false
    } else {
        cachedSources.value = cachedSources.value + readHostCache() + outcome.available
        isProbing.value = true
    }
}
