package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TextSourceCheck
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitCapturedTextSources
import dev.ipf.whitenoise.android.state.loadedTextForwardSource
import dev.ipf.whitenoise.android.state.validateLiveTextForwardPayload
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds

/** MDK checks for restored text sources outside the loaded window, bound to the owner that produced them. */
internal data class RestoredTextSourceVerdict(
    val accountRef: String,
    val runtimeGeneration: Int,
    val checksByMessageId: Map<String, TextSourceCheck>,
) {
    /** True when this verdict was produced for [account] under runtime [generation]. */
    fun ownedBy(
        account: String?,
        generation: Int,
    ): Boolean = accountRef == account && runtimeGeneration == generation

    /**
     * This verdict with every source [previous] found gone kept gone when [previous] has the same owner, so MDK's
     * rejection stays final for the request whatever a later check finds.
     */
    fun keepingRejectionsOf(previous: RestoredTextSourceVerdict?): RestoredTextSourceVerdict {
        if (previous == null || !previous.ownedBy(accountRef, runtimeGeneration)) return this
        val rejected = previous.checksByMessageId.filterValues { it.outcome == ForwardOffWindowSourceOutcome.Invalid }
        return copy(checksByMessageId = checksByMessageId + rejected)
    }
}

/**
 * The restored picker's text-source state, its confirm-time checks, and the request's payloads with every text
 * deadline the checks learned, so a forward saved before text carried a deadline still sends with one.
 */
internal class RestoredTextForwardValidation(
    val sourceState: ForwardMediaSourceState,
    val payloads: List<ForwardMessagePayload>,
    val canSubmit: () -> Boolean,
    val verifySubmit: (suspend () -> Boolean)?,
)

/**
 * Validates a restored request's text payloads the way [rememberRestoredForwardValidation] validates its media
 * (#6383). Every source is looked up in MDK, loaded or not, and live controller state can reject one meanwhile. The
 * state turns [ForwardMediaSourceState.Invalid] at the first saved, loaded or looked-up disappearing deadline, so the
 * restored picker discards with its usual notice. MDK's rejection of a source is final for the request, as the media
 * path's is. Confirm asks MDK about every source again before sending.
 */
@Composable
internal fun rememberRestoredTextForwardValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
): RestoredTextForwardValidation {
    val verdict = remember(request.requestId) { mutableStateOf<RestoredTextSourceVerdict?>(null) }
    val publish: (RestoredTextSourceVerdict) -> Unit = { verdict.value = it.keepingRejectionsOf(verdict.value) }
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val payloads = request.payloads.withLearnedTextDeadlines(controller, verdict.value, account, generation)
    val textPayloads = payloads.filterIsInstance<ForwardMessagePayload.Text>()
    val deadlines = textPayloads.mapNotNull { it.expiresAtSeconds?.takeIf { deadline -> deadline > 0uL } }.distinct()
    val nowSeconds = rememberForwardEligibilityNowSeconds(deadlines)
    val freshnessMs = LocalForwardNativeFreshnessIntervalMs.current
    // Keyed by every source id, not by which ones live state has yet to settle: a page that loads a copy of a source
    // while MDK is answering must not cancel the lookup, and a learned deadline must not start another round.
    LaunchedEffect(request.requestId, account, generation, textPayloads.map { it.sourceMessageIdHex }, freshnessMs) {
        if (account != null && textPayloads.isNotEmpty()) {
            controller.awaitCapturedTextSources(textPayloads, account, generation, false, freshnessMs) { checks ->
                publish(RestoredTextSourceVerdict(account, generation, checks))
            }
        }
    }
    return RestoredTextForwardValidation(
        sourceState = restoredTextSourceState(controller, textPayloads, nowSeconds, verdict.value, account, generation),
        payloads = payloads,
        canSubmit = {
            val owner = appState.activeAccountRef
            val runtime = appState.runtimeGeneration
            val current = request.payloads.withLearnedTextDeadlines(controller, verdict.value, owner, runtime)
            val texts = current.filterIsInstance<ForwardMessagePayload.Text>()
            restoredTextSourceState(controller, texts, forwardEpochSecondsNow(), verdict.value, owner, runtime) ==
                ForwardMediaSourceState.Valid
        },
        verifySubmit =
            if (textPayloads.isEmpty()) {
                null
            } else {
                { verifyRestoredTextForSubmit(appState, controller, textPayloads, freshnessMs, publish) }
            },
    )
}

/**
 * Fills each text payload saved without a deadline from its loaded row or from [verdict]'s MDK row, when [verdict]
 * belongs to [account] and [generation]. Other payloads and their order are kept.
 */
private fun List<ForwardMessagePayload>.withLearnedTextDeadlines(
    controller: ConversationController,
    verdict: RestoredTextSourceVerdict?,
    account: String?,
    generation: Int,
): List<ForwardMessagePayload> {
    val checks = verdict?.takeIf { it.ownedBy(account, generation) }?.checksByMessageId.orEmpty()
    return map { payload ->
        if (payload !is ForwardMessagePayload.Text || payload.expiresAtSeconds != null) return@map payload
        val learned =
            controller.loadedTextForwardSource(payload)?.record?.retentionExpiresAt
                ?: checks[payload.sourceMessageIdHex]?.expiresAtSeconds
        if (learned == null) payload else payload.copy(expiresAtSeconds = learned)
    }
}

/**
 * Aggregates live and MDK verdicts across restored text payloads (Invalid > Pending > Valid). Live state can reject a
 * source, but only MDK's answer settles one as present: a loaded row may be an older copy that the chat's first page
 * loads while MDK is answering. A verdict produced for another account or runtime never settles a source.
 */
@Suppress("LongParameterList")
internal fun restoredTextSourceState(
    controller: ConversationController,
    payloads: List<ForwardMessagePayload.Text>,
    nowSeconds: ULong,
    verdict: RestoredTextSourceVerdict?,
    account: String?,
    generation: Int,
): ForwardMediaSourceState {
    val settled = verdict?.takeIf { it.ownedBy(account, generation) }?.checksByMessageId.orEmpty()
    val states =
        payloads.map { payload ->
            val checked = settled[payload.sourceMessageIdHex]?.outcome
            val live = controller.validateLiveTextForwardPayload(payload, nowSeconds)
            when {
                checked == ForwardOffWindowSourceOutcome.Invalid || live == ForwardMediaSourceState.Invalid ->
                    ForwardMediaSourceState.Invalid
                checked == ForwardOffWindowSourceOutcome.Valid -> ForwardMediaSourceState.Valid
                else -> ForwardMediaSourceState.Pending
            }
        }
    return when {
        ForwardMediaSourceState.Invalid in states -> ForwardMediaSourceState.Invalid
        ForwardMediaSourceState.Pending in states -> ForwardMediaSourceState.Pending
        else -> ForwardMediaSourceState.Valid
    }
}

/**
 * Asks MDK about every restored text source right before sending, loaded or not, so neither a loaded copy of a source
 * nor a lookup cancelled while the restore checked it can let Confirm send a source deleted or expired since. A failed
 * lookup is tried again, as the restore's own check is, for as long as this submission owns the picker: dismissing it
 * or changing its selection cancels the check. A source found gone is published through [publish], which makes the
 * picker discard the request with its notice.
 */
@Suppress("LongParameterList")
private suspend fun verifyRestoredTextForSubmit(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    payloads: List<ForwardMessagePayload.Text>,
    freshnessMs: Long,
    publish: (RestoredTextSourceVerdict) -> Unit,
): Boolean {
    val account = appState.activeAccountRef ?: return false
    val generation = appState.runtimeGeneration
    val last =
        controller.awaitCapturedTextSources(payloads, account, generation, false, freshnessMs) { checks ->
            if (checks.values.any { it.outcome == ForwardOffWindowSourceOutcome.Invalid }) {
                publish(RestoredTextSourceVerdict(account, generation, checks))
            }
        }
    return last != null && last.values.all { it.outcome == ForwardOffWindowSourceOutcome.Valid }
}

/** Holds confirm until every restored text source is valid, and discards the restore once any source is gone. */
internal fun RestoredForwardGateState.withTextSource(state: ForwardMediaSourceState): RestoredForwardGateState =
    RestoredForwardGateState(
        confirmEnabled = confirmEnabled && state == ForwardMediaSourceState.Valid,
        shouldDiscard = shouldDiscard || state == ForwardMediaSourceState.Invalid,
    )

/** Runs [first] and then [second] before submission, when either check is needed. */
internal fun combineRestoredSubmitChecks(
    first: (suspend () -> Boolean)?,
    second: (suspend () -> Boolean)?,
): (suspend () -> Boolean)? =
    when {
        first == null -> second
        second == null -> first
        else -> {
            { first() && second() }
        }
    }
