package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardEpochSecondsNow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TextSourceCheck
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.loadedTextForwardSource
import dev.ipf.whitenoise.android.state.validateLiveTextForwardPayload
import dev.ipf.whitenoise.android.state.validateOffWindowTextForwardPayload
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds
import kotlinx.coroutines.delay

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
 * (#6383). Loaded sources are judged from live controller state, sources outside the window are looked up in MDK, and
 * the state turns [ForwardMediaSourceState.Invalid] at the first saved, loaded or looked-up disappearing deadline, so
 * the restored picker discards with its usual notice. MDK's rejection of a source is final for the request, as the
 * media path's is. Confirm re-checks every source before sending.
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
    val pending =
        textPayloads.filter {
            controller.validateLiveTextForwardPayload(it, nowSeconds) == ForwardMediaSourceState.Pending
        }
    val freshnessMs = LocalForwardNativeFreshnessIntervalMs.current
    // Keyed by source id, so a deadline learned from the lookup does not start another round.
    LaunchedEffect(request.requestId, account, generation, pending.map { it.sourceMessageIdHex }, freshnessMs) {
        if (account != null && pending.isNotEmpty()) {
            lookUpRestoredTextSources(appState, controller, account, generation, pending, freshnessMs, publish)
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
 * Aggregates live and MDK verdicts across restored text payloads (Invalid > Pending > Valid). A verdict produced for
 * another account or runtime never settles a source. MDK's rejection outranks the live row, which may be an older copy
 * that the chat's first page loads after the lookup.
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
                checked == ForwardOffWindowSourceOutcome.Invalid -> ForwardMediaSourceState.Invalid
                live != ForwardMediaSourceState.Pending -> live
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
 * Looks [payloads] up in MDK and passes each round to [onRound], retrying transient failures with the media path's
 * bounded backoff and then every [freshnessMs]. Returns the round in which every source settled or one was gone, the
 * unsettled round when [freshnessMs] allows no further try, or null once the owner changes.
 */
@Suppress("LongParameterList", "ReturnCount")
private suspend fun lookUpRestoredTextSources(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
    generation: Int,
    payloads: List<ForwardMessagePayload.Text>,
    freshnessMs: Long,
    onRound: (RestoredTextSourceVerdict) -> Unit,
): RestoredTextSourceVerdict? {
    var attempt = 0
    while (true) {
        val checks = payloads.associate { it.sourceMessageIdHex to controller.validateOffWindowTextForwardPayload(it) }
        if (appState.activeAccountRef != account || appState.runtimeGeneration != generation) return null
        val round = RestoredTextSourceVerdict(account, generation, checks)
        onRound(round)
        val outcomes = checks.values.map(TextSourceCheck::outcome)
        val unsettled =
            ForwardOffWindowSourceOutcome.Indeterminate in outcomes &&
                ForwardOffWindowSourceOutcome.Invalid !in outcomes
        val wait =
            if (attempt < FORWARD_INDETERMINATE_RETRY_LIMIT) {
                FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1)
            } else {
                freshnessMs
            }
        if (!unsettled || wait <= 0L) return round
        attempt += 1
        delay(wait)
    }
}

/**
 * Re-checks every restored text source right before sending, asking MDK about any outside the loaded window, so a
 * source deleted or expired since the picker restored cannot be sent. A failed lookup is tried again, as the restore's
 * own check is, for as long as this submission owns the picker: dismissing it or changing its selection cancels the
 * check. A source found gone is published through [publish], which makes the picker discard the request with its
 * notice.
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
        lookUpRestoredTextSources(appState, controller, account, generation, payloads, freshnessMs) { round ->
            val outcomes = round.checksByMessageId.values.map(TextSourceCheck::outcome)
            if (ForwardOffWindowSourceOutcome.Invalid in outcomes) publish(round)
        }
    return last != null && last.checksByMessageId.values.all { it.outcome == ForwardOffWindowSourceOutcome.Valid }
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
