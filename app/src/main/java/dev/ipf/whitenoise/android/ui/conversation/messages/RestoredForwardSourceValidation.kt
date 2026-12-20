@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.MutableState
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.state.validateOffWindowMediaForwardPayload
import kotlinx.coroutines.delay

/** Off-window source validation outcomes for restored media payloads, bound to one account and runtime generation. */
internal data class RestoredSourceVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val outcomesByMessageId: Map<String, ForwardOffWindowSourceOutcome>,
    val verifiedViaMdk: Set<String> = emptySet(),
) {
    /** Aggregates off-window outcomes with live controller state (Invalid > Pending > Valid). */
    fun resolve(
        liveState: ForwardMediaSourceState,
        pendingPayloads: List<ForwardMessagePayload.Media>,
        account: String?,
        generation: Int,
    ): ForwardMediaSourceState =
        when {
            liveState != ForwardMediaSourceState.Pending -> liveState
            accountRef != account || runtimeGeneration != generation -> ForwardMediaSourceState.Pending
            pendingPayloads.any {
                outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Invalid
            } -> ForwardMediaSourceState.Invalid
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
            repeat(mediaPayloads.size + RESTORED_OFF_WINDOW_EXTRA_PASSES) {
                val liveState = restoredMediaSourceState(controller, mediaPayloads)
                if (liveState == ForwardMediaSourceState.Invalid) return false
                val pending = pendingRestoredMediaPayloads(controller, mediaPayloads, liveState)
                if (pending.isEmpty()) return true
                if (account == null) return false
                val fresh =
                    validatePendingRestoredSources(appState, controller, account, generation, pending) ?: return false
                trackers.offWindowVerdict.value = fresh
                val resolved = fresh.resolve(liveState, pending, account, generation)
                if (resolved == ForwardMediaSourceState.Invalid) return false
                if (resolved == ForwardMediaSourceState.Valid) return true
                if (fresh.hasIndeterminate(pending)) trackers.sourceRecoveryEpoch.intValue += 1
                val anyTransient =
                    pending.any {
                        fresh.outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Indeterminate
                    }
                if (anyTransient) return false
            }
            return false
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

/** Validates off-window restored media sources and keeps retrying periodically while any verdict is indeterminate. */
@Suppress("LongParameterList")
internal suspend fun observeRestoredSourceValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    freshnessIntervalMs: Long,
    offWindowVerdictState: MutableState<RestoredSourceVerdict?>,
) {
    var verdict = validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads)
    if (verdict != null) offWindowVerdictState.value = verdict
    var keepRetrying = verdict != null && verdict.hasIndeterminate(pendingPayloads) && freshnessIntervalMs > 0L
    while (keepRetrying) {
        delay(freshnessIntervalMs)
        val sameOwner = appState.activeAccountRef == account && appState.runtimeGeneration == generation
        if (sameOwner) {
            verdict = validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads)
            if (verdict != null) offWindowVerdictState.value = verdict
            keepRetrying = verdict != null && verdict.hasIndeterminate(pendingPayloads)
        } else {
            keepRetrying = false
        }
    }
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
    val outcomes = linkedMapOf<String, ForwardOffWindowSourceOutcome>()
    val verifiedViaMdk = mutableSetOf<String>()
    val isOwned = { appState.activeAccountRef == account && appState.runtimeGeneration == generation }
    for (payload in pendingPayloads) {
        val settled = RestoredSourceVerdict.validateSingle(controller, payload, isOwned) ?: return null
        outcomes[payload.sourceMessageIdHex] = settled.first
        if (settled.second && settled.first == ForwardOffWindowSourceOutcome.Valid) {
            verifiedViaMdk += payload.sourceMessageIdHex
        }
    }
    val stableVerified =
        if (controller.timelineVersioned.version == timelineVersionBefore) verifiedViaMdk else emptySet()
    return RestoredSourceVerdict(account, generation, outcomes, stableVerified)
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
