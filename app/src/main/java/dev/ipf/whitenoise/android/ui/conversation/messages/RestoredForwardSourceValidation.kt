@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.state.validateOffWindowMediaForwardPayload
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield

/** Off-window source validation outcomes for restored media payloads, bound to one account and runtime generation. */
internal data class RestoredSourceVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val outcomesByMessageId: Map<String, ForwardOffWindowSourceOutcome>,
    val verifiedViaMdk: Set<String> = emptySet(),
    val timelineVersion: Long? = null,
) {
    /** Aggregates off-window outcomes with live controller state (Invalid > Pending > Valid). */
    fun resolve(
        liveState: ForwardMediaSourceState,
        pendingPayloads: List<ForwardMessagePayload.Media>,
        account: String?,
        generation: Int,
        expectedTimelineVersion: Long,
    ): ForwardMediaSourceState =
        when {
            liveState != ForwardMediaSourceState.Pending -> liveState
            accountRef != account || runtimeGeneration != generation -> ForwardMediaSourceState.Pending
            pendingPayloads.any {
                outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Invalid
            } -> ForwardMediaSourceState.Invalid
            matchesTimelineVersion(expectedTimelineVersion) &&
                pendingPayloads.all {
                    outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Valid &&
                        it.sourceMessageIdHex in verifiedViaMdk
                } -> ForwardMediaSourceState.Valid
            else -> ForwardMediaSourceState.Pending
        }

    /** True when any pending payload settled transiently or without MDK proof and should retry while mounted. */
    fun hasIndeterminate(pendingPayloads: List<ForwardMessagePayload.Media>): Boolean =
        pendingPayloads.any { payload ->
            val outcome = outcomesByMessageId[payload.sourceMessageIdHex]
            outcome == ForwardOffWindowSourceOutcome.Indeterminate ||
                (outcome == ForwardOffWindowSourceOutcome.Valid && payload.sourceMessageIdHex !in verifiedViaMdk)
        }

    /** True when every pending payload passed MDK lookup on the exact current [expectedTimelineVersion]. */
    fun matchesTimelineVersion(expectedTimelineVersion: Long): Boolean = timelineVersion == expectedTimelineVersion

    /** True when all pending payloads passed MDK but a concurrent timeline update invalidated provenance. */
    fun isTimelineShiftOnly(pendingPayloads: List<ForwardMessagePayload.Media>): Boolean =
        pendingPayloads.isNotEmpty() &&
            pendingPayloads.all {
                outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Valid
            } &&
            hasIndeterminate(pendingPayloads)

    companion object {
        private const val RESTORED_OFF_WINDOW_EXTRA_PASSES = 4

        /** Loops off-window restored validation until every pending source passes MDK on an unchanged timeline. */
        @Suppress("LongParameterList", "ReturnCount")
        suspend fun verifyAllOffWindow(
            appState: WhiteNoiseAppState,
            controller: ConversationController,
            account: String?,
            generation: Int,
            mediaPayloads: List<ForwardMessagePayload.Media>,
            trackers: RestoredForwardTrackers,
        ): Boolean {
            var publishedUnsettled = false
            try {
                repeat(mediaPayloads.size + RESTORED_OFF_WINDOW_EXTRA_PASSES) {
                    val liveState = restoredMediaSourceState(controller, mediaPayloads)
                    if (liveState == ForwardMediaSourceState.Invalid) return false
                    val pending = pendingRestoredMediaPayloads(controller, mediaPayloads, liveState)
                    if (pending.isEmpty()) {
                        publishedUnsettled = false
                        return true
                    }
                    if (account == null) return false
                    val invalidationEpochBefore = trackers.sourceInvalidationEpoch
                    val fresh =
                        validatePendingRestoredSources(appState, controller, account, generation, pending)
                            ?: return false
                    if (!trackers.publishSourceVerdict(fresh, invalidationEpochBefore)) return false
                    val resolved =
                        fresh.resolve(liveState, pending, account, generation, controller.timelineVersioned.version)
                    if (resolved == ForwardMediaSourceState.Invalid) {
                        publishedUnsettled = false
                        return false
                    }
                    if (resolved == ForwardMediaSourceState.Valid) {
                        publishedUnsettled = false
                        return true
                    }
                    publishedUnsettled = true
                    val anyTransient =
                        pending.any {
                            fresh.outcomesByMessageId[it.sourceMessageIdHex] ==
                                ForwardOffWindowSourceOutcome.Indeterminate
                        }
                    if (anyTransient) return false
                }
                return false
            } finally {
                if (publishedUnsettled) {
                    trackers.sourceRecoveryEpoch.intValue += 1
                }
            }
        }

        /** Validates one off-window payload with bounded retry, returning `(outcome, usedMdk)` or null if stale. */
        suspend fun validateSingle(
            controller: ConversationController,
            payload: ForwardMessagePayload.Media,
            isOwned: () -> Boolean,
        ): Pair<ForwardOffWindowSourceOutcome, Boolean>? {
            if (!isOwned()) return null
            val isOffWindow = {
                controller.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false) ==
                    ForwardMediaSourceState.Pending
            }
            var usedMdk = isOffWindow()
            var result = controller.validateOffWindowMediaForwardPayload(payload)
            var attempt = 0
            while (
                result == ForwardOffWindowSourceOutcome.Indeterminate &&
                attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
            ) {
                delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
                if (!isOwned()) break
                usedMdk = isOffWindow()
                result = controller.validateOffWindowMediaForwardPayload(payload)
                attempt++
            }
            return if (isOwned()) result to usedMdk else null
        }
    }
}

/** Validates off-window restored media sources with prompt timeline-shift retries and periodic recovery. */
@Suppress("LongParameterList")
internal suspend fun observeRestoredSourceValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    freshnessIntervalMs: Long,
    trackers: RestoredForwardTrackers,
) {
    var invalidationEpochBefore = trackers.sourceInvalidationEpoch
    var verdict = validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads)
    if (verdict == null || !trackers.publishSourceVerdict(verdict, invalidationEpochBefore)) return
    var immediateTimelineRetries = 0
    var keepRetrying = verdict.hasIndeterminate(pendingPayloads)
    while (keepRetrying) {
        val nextRetries =
            verdict?.let {
                nextRestoredSourceRetryCount(it, pendingPayloads, immediateTimelineRetries, freshnessIntervalMs)
            }
        val canRetry =
            nextRetries != null &&
                appState.activeAccountRef == account &&
                appState.runtimeGeneration == generation
        if (canRetry) {
            immediateTimelineRetries = nextRetries
            invalidationEpochBefore = trackers.sourceInvalidationEpoch
            verdict = validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads)
            val published = verdict != null && trackers.publishSourceVerdict(verdict, invalidationEpochBefore)
            keepRetrying = published && verdict.hasIndeterminate(pendingPayloads)
        } else {
            keepRetrying = false
        }
    }
}

/** Yields promptly on timeline-shift retries, or delays by [freshnessIntervalMs], returning null when disabled. */
private suspend fun nextRestoredSourceRetryCount(
    verdict: RestoredSourceVerdict,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    immediateTimelineRetries: Int,
    freshnessIntervalMs: Long,
): Int? =
    when {
        verdict.isTimelineShiftOnly(pendingPayloads) &&
            immediateTimelineRetries < FORWARD_INDETERMINATE_RETRY_LIMIT -> {
            yield()
            immediateTimelineRetries + 1
        }
        freshnessIntervalMs > 0L -> {
            delay(freshnessIntervalMs)
            0
        }
        else -> null
    }

/** Validates off-window restored media sources independently through MDK with bounded retry on transient errors. */
internal suspend fun validatePendingRestoredSources(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String?,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
): RestoredSourceVerdict? {
    val timelineVersionBefore = controller.timelineVersioned.version
    val isOwned = { appState.activeAccountRef == account && appState.runtimeGeneration == generation }
    val results =
        coroutineScope {
            pendingPayloads
                .map { payload ->
                    async {
                        payload.sourceMessageIdHex to RestoredSourceVerdict.validateSingle(controller, payload, isOwned)
                    }
                }.awaitAll()
        }
    val outcomes = linkedMapOf<String, ForwardOffWindowSourceOutcome>()
    val verifiedViaMdk = mutableSetOf<String>()
    for ((messageIdHex, settled) in results) {
        val pair = settled ?: return null
        outcomes[messageIdHex] = pair.first
        if (pair.second && pair.first == ForwardOffWindowSourceOutcome.Valid) {
            verifiedViaMdk += messageIdHex
        }
    }
    val timelineStable = controller.timelineVersioned.version == timelineVersionBefore
    val stableVerified = if (timelineStable) verifiedViaMdk else emptySet()
    val stampedVersion = if (timelineStable) timelineVersionBefore else null
    return RestoredSourceVerdict(account, generation, outcomes, stableVerified, stampedVersion)
}

/** Aggregates tri-state live validation across restored media payloads (Invalid > Pending > Valid). */
internal fun restoredMediaSourceState(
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

/** Returns only those restored media payloads whose live source state is still pending off-window validation. */
internal fun pendingRestoredMediaPayloads(
    controller: ConversationController,
    mediaPayloads: List<ForwardMessagePayload.Media>,
    liveSourceState: ForwardMediaSourceState,
): List<ForwardMessagePayload.Media> =
    if (liveSourceState == ForwardMediaSourceState.Pending) {
        mediaPayloads.filter {
            controller.validateLiveMediaForwardPayload(it, allowOffWindowRetained = false) ==
                ForwardMediaSourceState.Pending
        }
    } else {
        emptyList()
    }
