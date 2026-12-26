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
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.validateLiveTextForwardPayload
import dev.ipf.whitenoise.android.state.validateOffWindowTextForwardPayload
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds
import kotlinx.coroutines.delay

/** MDK outcomes for restored text sources outside the loaded window, bound to the owner that produced them. */
internal data class RestoredTextSourceVerdict(
    val accountRef: String,
    val runtimeGeneration: Int,
    val outcomesByMessageId: Map<String, ForwardOffWindowSourceOutcome>,
) {
    /** True when this verdict was produced for [account] under runtime [generation]. */
    fun ownedBy(
        account: String?,
        generation: Int,
    ): Boolean = accountRef == account && runtimeGeneration == generation
}

/** The restored picker's text-source state plus its confirm-time checks. */
internal class RestoredTextForwardValidation(
    val sourceState: ForwardMediaSourceState,
    val canSubmit: () -> Boolean,
    val verifySubmit: (suspend () -> Boolean)?,
)

/**
 * Validates a restored request's text payloads the way [rememberRestoredForwardValidation] validates its media
 * (#6383). Loaded sources are judged from live controller state, sources outside the window are looked up in MDK, and
 * the state turns [ForwardMediaSourceState.Invalid] at the first saved or loaded disappearing deadline, so the
 * restored picker discards with its usual notice. Confirm re-checks every source before sending.
 */
@Composable
internal fun rememberRestoredTextForwardValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
): RestoredTextForwardValidation {
    val textPayloads = remember(request) { request.payloads.filterIsInstance<ForwardMessagePayload.Text>() }
    val verdict = remember(request.requestId) { mutableStateOf<RestoredTextSourceVerdict?>(null) }
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val nowSeconds = rememberForwardEligibilityNowSeconds(restoredTextDeadlines(controller, textPayloads))
    val pending =
        textPayloads.filter {
            controller.validateLiveTextForwardPayload(it, nowSeconds) == ForwardMediaSourceState.Pending
        }
    val freshnessMs = LocalForwardNativeFreshnessIntervalMs.current
    LaunchedEffect(request.requestId, account, generation, pending, freshnessMs) {
        if (account != null && pending.isNotEmpty()) {
            observeRestoredTextSources(appState, controller, account, generation, pending, freshnessMs) {
                verdict.value = it
            }
        }
    }
    return RestoredTextForwardValidation(
        sourceState = restoredTextSourceState(controller, textPayloads, nowSeconds, verdict.value, account, generation),
        canSubmit = {
            val owner = appState.activeAccountRef
            val now = forwardEpochSecondsNow()
            restoredTextSourceState(controller, textPayloads, now, verdict.value, owner, appState.runtimeGeneration) ==
                ForwardMediaSourceState.Valid
        },
        verifySubmit =
            if (textPayloads.isEmpty()) {
                null
            } else {
                { verifyRestoredTextForSubmit(appState, controller, textPayloads) { verdict.value = it } }
            },
    )
}

/** Every known disappearing deadline of [payloads]: the saved one, or the loaded source row's for older entries. */
private fun restoredTextDeadlines(
    controller: ConversationController,
    payloads: List<ForwardMessagePayload.Text>,
): List<ULong> =
    payloads
        .mapNotNull { payload ->
            payload.expiresAtSeconds
                ?: controller.timeline
                    .firstOrNull { it.record.messageIdHex == payload.sourceMessageIdHex }
                    ?.record
                    ?.retentionExpiresAt
        }.filter { it > 0uL }
        .distinct()

/**
 * Aggregates live and MDK verdicts across restored text payloads (Invalid > Pending > Valid). A verdict produced for
 * another account or runtime never settles a source.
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
    val settled = verdict?.takeIf { it.ownedBy(account, generation) }?.outcomesByMessageId.orEmpty()
    val states =
        payloads.map { payload ->
            val live = controller.validateLiveTextForwardPayload(payload, nowSeconds)
            if (live != ForwardMediaSourceState.Pending) {
                live
            } else {
                when (settled[payload.sourceMessageIdHex]) {
                    ForwardOffWindowSourceOutcome.Valid -> ForwardMediaSourceState.Valid
                    ForwardOffWindowSourceOutcome.Invalid -> ForwardMediaSourceState.Invalid
                    ForwardOffWindowSourceOutcome.Indeterminate, null -> ForwardMediaSourceState.Pending
                }
            }
        }
    return when {
        ForwardMediaSourceState.Invalid in states -> ForwardMediaSourceState.Invalid
        ForwardMediaSourceState.Pending in states -> ForwardMediaSourceState.Pending
        else -> ForwardMediaSourceState.Valid
    }
}

/**
 * Looks [pending] sources up in MDK and publishes each round, retrying transient failures with the media path's
 * bounded backoff and then every [freshnessMs] while the picker stays mounted. Stops once every source settles, any is
 * gone, or the owner changes.
 */
@Suppress("LongParameterList")
private suspend fun observeRestoredTextSources(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
    generation: Int,
    pending: List<ForwardMessagePayload.Text>,
    freshnessMs: Long,
    publish: (RestoredTextSourceVerdict) -> Unit,
) {
    var attempt = 0
    var done = false
    while (!done) {
        val outcomes = pending.associate { it.sourceMessageIdHex to controller.validateOffWindowTextForwardPayload(it) }
        val owned = appState.activeAccountRef == account && appState.runtimeGeneration == generation
        if (owned) publish(RestoredTextSourceVerdict(account, generation, outcomes))
        val unsettled =
            ForwardOffWindowSourceOutcome.Indeterminate in outcomes.values &&
                ForwardOffWindowSourceOutcome.Invalid !in outcomes.values
        val wait =
            if (attempt < FORWARD_INDETERMINATE_RETRY_LIMIT) {
                FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1)
            } else {
                freshnessMs
            }
        done = !owned || !unsettled || wait <= 0L
        if (!done) {
            attempt += 1
            delay(wait)
        }
    }
}

/**
 * Re-checks every restored text source right before sending, asking MDK about any outside the loaded window, so a
 * source deleted or expired since the picker restored cannot be sent. A source found gone is published through
 * [publish], which makes the picker discard the request with its notice.
 */
private suspend fun verifyRestoredTextForSubmit(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    payloads: List<ForwardMessagePayload.Text>,
    publish: (RestoredTextSourceVerdict) -> Unit,
): Boolean {
    val account = appState.activeAccountRef ?: return false
    val generation = appState.runtimeGeneration
    val outcomes = payloads.associate { it.sourceMessageIdHex to controller.validateOffWindowTextForwardPayload(it) }
    val owned = appState.activeAccountRef == account && appState.runtimeGeneration == generation
    if (owned && ForwardOffWindowSourceOutcome.Invalid in outcomes.values) {
        publish(RestoredTextSourceVerdict(account, generation, outcomes))
    }
    return owned && outcomes.values.all { it == ForwardOffWindowSourceOutcome.Valid }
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
