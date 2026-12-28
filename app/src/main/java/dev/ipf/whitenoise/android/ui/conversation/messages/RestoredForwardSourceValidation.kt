@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitNextForwardFreshnessCheck
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.state.validateOffWindowMediaForwardPayload
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.yield

/** Off-window source validation outcomes for restored media payloads, bound to one account and runtime generation. */
internal data class RestoredSourceVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val outcomesByMessageId: Map<String, ForwardOffWindowSourceOutcome>,
    val verifiedViaMdk: Set<String> = emptySet(),
) {
    /** True when this verdict recorded an authoritative MDK rejection for [account] and [generation]. */
    fun hasAuthoritativeInvalid(
        account: String?,
        generation: Int,
    ): Boolean =
        accountRef == account &&
            runtimeGeneration == generation &&
            outcomesByMessageId.values.any { it == ForwardOffWindowSourceOutcome.Invalid }

    /** Aggregates off-window outcomes with live controller state (Invalid > Pending > Valid). */
    fun resolve(
        liveState: ForwardMediaSourceState,
        pendingPayloads: List<ForwardMessagePayload.Media>,
        account: String?,
        generation: Int,
    ): ForwardMediaSourceState =
        when {
            liveState == ForwardMediaSourceState.Invalid -> ForwardMediaSourceState.Invalid
            hasAuthoritativeInvalid(account, generation) -> ForwardMediaSourceState.Invalid
            liveState != ForwardMediaSourceState.Pending -> liveState
            accountRef != account || runtimeGeneration != generation -> ForwardMediaSourceState.Pending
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

    /** True when all pending payloads resolved valid without transient errors, but at least one lacked MDK proof. */
    fun isMissingMdkProofOnly(pendingPayloads: List<ForwardMessagePayload.Media>): Boolean =
        pendingPayloads.isNotEmpty() &&
            pendingPayloads.all {
                outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Valid
            } &&
            hasIndeterminate(pendingPayloads)

    companion object {
        private const val RESTORED_OFF_WINDOW_EXTRA_PASSES = 4

        /** Loops off-window restored validation until every currently pending source passes a fresh MDK check. */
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
                    if (trackers.offWindowVerdict.value?.hasAuthoritativeInvalid(account, generation) == true) {
                        publishedUnsettled = false
                        return false
                    }
                    val liveState = restoredMediaSourceState(controller, mediaPayloads)
                    if (liveState == ForwardMediaSourceState.Invalid) return false
                    val pending = pendingRestoredMediaPayloads(controller, mediaPayloads, liveState)
                    if (pending.isEmpty()) {
                        publishedUnsettled = false
                        return true
                    }
                    if (account == null) return false
                    val invalidationEpochBefore = trackers.sourceInvalidationEpoch
                    val timelineVersionBefore = controller.timelineVersioned.version
                    val fresh =
                        validatePendingRestoredSources(appState, controller, account, generation, pending)
                            ?: return false
                    if (!trackers.publishSourceVerdict(fresh, invalidationEpochBefore)) return false
                    val liveStateAfter = restoredMediaSourceState(controller, mediaPayloads)
                    val pendingAfter = pendingRestoredMediaPayloads(controller, mediaPayloads, liveStateAfter)
                    val resolved = fresh.resolve(liveStateAfter, pendingAfter, account, generation)
                    if (resolved == ForwardMediaSourceState.Invalid) {
                        publishedUnsettled = false
                        return false
                    }
                    val siblingTimelineShifted =
                        mediaPayloads.size > 1 && controller.timelineVersioned.version != timelineVersionBefore
                    if (resolved == ForwardMediaSourceState.Valid && !siblingTimelineShifted) {
                        publishedUnsettled = false
                        return true
                    }
                    publishedUnsettled = true
                    val anyTransient =
                        pendingAfter.any {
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

        /** Validates one off-window payload once, returning `(outcome, usedMdk)` or null if owner changed. */
        suspend fun validateSingleOnce(
            controller: ConversationController,
            payload: ForwardMessagePayload.Media,
            isOwned: () -> Boolean,
        ): Pair<ForwardOffWindowSourceOutcome, Boolean>? {
            if (!isOwned()) return null
            val usedMdk =
                controller.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false) ==
                    ForwardMediaSourceState.Pending
            val result = controller.validateOffWindowMediaForwardPayload(payload)
            return if (isOwned()) result to usedMdk else null
        }
    }
}

/** Validates off-window restored media sources with prompt MDK-proof retries and periodic recovery. */
@Suppress("LongParameterList")
internal suspend fun observeRestoredSourceValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    freshnessIntervalMs: Long,
    lifecycle: Lifecycle,
    trackers: RestoredForwardTrackers,
) {
    var invalidationEpochBefore = trackers.sourceInvalidationEpoch
    var verdict =
        validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads, lifecycle)
    if (verdict == null || !trackers.publishSourceVerdict(verdict, invalidationEpochBefore)) return
    var immediateRetries = 0
    var keepRetrying = verdict.hasIndeterminate(pendingPayloads)
    while (keepRetrying) {
        val nextRetries =
            verdict?.let {
                nextRestoredSourceRetryCount(it, pendingPayloads, immediateRetries, freshnessIntervalMs, lifecycle)
            }
        val canRetry =
            nextRetries != null &&
                appState.activeAccountRef == account &&
                appState.runtimeGeneration == generation
        if (canRetry) {
            immediateRetries = nextRetries
            invalidationEpochBefore = trackers.sourceInvalidationEpoch
            verdict =
                validatePendingRestoredSources(
                    appState,
                    controller,
                    account,
                    generation,
                    pendingPayloads,
                    lifecycle,
                )
            val published = verdict != null && trackers.publishSourceVerdict(verdict, invalidationEpochBefore)
            keepRetrying = published && verdict.hasIndeterminate(pendingPayloads)
        } else {
            keepRetrying = false
        }
    }
}

/** Yields promptly when a round lacked MDK proof, or delays by [freshnessIntervalMs], returning null when disabled. */
private suspend fun nextRestoredSourceRetryCount(
    verdict: RestoredSourceVerdict,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    immediateRetries: Int,
    freshnessIntervalMs: Long,
    lifecycle: Lifecycle,
): Int? =
    when {
        verdict.isMissingMdkProofOnly(pendingPayloads) &&
            immediateRetries < FORWARD_INDETERMINATE_RETRY_LIMIT -> {
            yield()
            immediateRetries + 1
        }
        freshnessIntervalMs > 0L -> {
            awaitNextForwardFreshnessCheck(freshnessIntervalMs, lifecycle)
            0
        }
        else -> null
    }

/**
 * Validates all off-window restored media sources together in bounded-concurrency synchronized rounds.
 * If any sibling returns [ForwardOffWindowSourceOutcome.Indeterminate], the entire round retries together so
 * an earlier sibling's pre-retry verdict can never survive a concurrent edit during another sibling's backoff.
 * With a [lifecycle], no round starts while it is stopped; an overdue retry runs once the screen starts again.
 */
@Suppress("ReturnCount")
internal suspend fun validatePendingRestoredSources(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String?,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    lifecycle: Lifecycle? = null,
): RestoredSourceVerdict? {
    val isOwned = { appState.activeAccountRef == account && appState.runtimeGeneration == generation }
    val semaphore = Semaphore(OFF_WINDOW_VALIDATION_CONCURRENCY)
    var attempt = 0
    while (true) {
        lifecycle?.currentStateFlow?.first { it.isAtLeast(Lifecycle.State.STARTED) }
        if (!isOwned()) return null
        val verdict =
            runSynchronizedValidationRound(controller, account, generation, pendingPayloads, semaphore, isOwned)
                ?: return null
        val anyInvalid =
            pendingPayloads.any { payload ->
                verdict.outcomesByMessageId[payload.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Invalid
            }
        val anyTransient =
            pendingPayloads.any { payload ->
                verdict.outcomesByMessageId[payload.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Indeterminate
            }
        if (anyInvalid || !anyTransient || attempt >= FORWARD_INDETERMINATE_RETRY_LIMIT) {
            return verdict
        }
        delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
        if (!isOwned()) return null
        attempt++
    }
}

/** Runs one bounded-concurrency validation round across every payload in [pendingPayloads]. */
@Suppress("LongParameterList")
private suspend fun runSynchronizedValidationRound(
    controller: ConversationController,
    account: String?,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    semaphore: Semaphore,
    isOwned: () -> Boolean,
): RestoredSourceVerdict? {
    val results =
        coroutineScope {
            pendingPayloads
                .map { payload ->
                    async {
                        semaphore.withPermit {
                            payload.sourceMessageIdHex to
                                RestoredSourceVerdict.validateSingleOnce(controller, payload, isOwned)
                        }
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
    return RestoredSourceVerdict(account, generation, outcomes, verifiedViaMdk)
}

private const val OFF_WINDOW_VALIDATION_CONCURRENCY = 4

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
