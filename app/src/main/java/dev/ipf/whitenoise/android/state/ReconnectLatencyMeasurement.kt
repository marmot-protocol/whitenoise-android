package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AppPerformanceOperationSnapshotFfi
import dev.ipf.marmotkit.AppPerformanceSnapshotFfi
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult

/** One closed banner transition ready to be stamped onto the monotonic clock. */
internal data class ConnectivityBannerTransition(
    val phase: PerformancePhase,
    val connectedFlashCompleted: Boolean = false,
)

/** One privacy-safe monotonic banner transition recorded separately from message recovery phases. */
internal data class ConnectivityBannerTimingSample(
    val phase: PerformancePhase,
    val recordedAtMillis: Long,
    val connectedFlashCompleted: Boolean = false,
)

/**
 * Bounded, identifier-free ring buffer for rendered connectivity banner transitions.
 * Records only closed `CONNECTION_BANNER_*` phases and monotonic timestamps.
 */
internal class ConnectivityBannerTimingRecorder(
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    private val limit: Int = DEFAULT_BANNER_SAMPLE_LIMIT,
) {
    private val lock = Any()
    private val recent = ArrayDeque<ConnectivityBannerTimingSample>()

    /** Records a closed banner transition on the monotonic clock, deduplicating steady repeats. */
    fun record(transition: ConnectivityBannerTransition) = record(transition.phase, transition.connectedFlashCompleted)

    /** Records a closed banner transition on the monotonic clock, deduplicating steady repeats. */
    fun record(
        phase: PerformancePhase,
        connectedFlashCompleted: Boolean = false,
    ) {
        if (phase !in BANNER_PHASES) return
        val flashCompleted = connectedFlashCompleted && phase == PerformancePhase.CONNECTION_BANNER_HIDDEN
        synchronized(lock) {
            if (recent.lastOrNull()?.phase == phase) return
            recent.addLast(
                ConnectivityBannerTimingSample(
                    phase = phase,
                    recordedAtMillis = nowMillis(),
                    connectedFlashCompleted = flashCompleted,
                ),
            )
            while (recent.size > limit) recent.removeFirst()
        }
    }

    /** Returns an immutable snapshot of recent monotonic banner transitions. */
    fun samples(): List<ConnectivityBannerTimingSample> = synchronized(lock) { recent.toList() }

    private companion object {
        const val DEFAULT_BANNER_SAMPLE_LIMIT = 128
        val BANNER_PHASES =
            setOf(
                PerformancePhase.CONNECTION_BANNER_HIDDEN,
                PerformancePhase.CONNECTION_BANNER_OFFLINE,
                PerformancePhase.CONNECTION_BANNER_CONNECTING,
                PerformancePhase.CONNECTION_BANNER_CATCHING_UP,
                PerformancePhase.CONNECTION_BANNER_CONNECTED,
            )
    }
}

/** Observed timing of the Connected acknowledgement banner after a settled route edge. */
internal data class BannerRecoveryTiming(
    val connectedAtMillis: Long?,
    val hiddenAfterConnectedAtMillis: Long?,
    val connectedDelayMillis: Long?,
    val connectedDisplayMillis: Long?,
) {
    /** Whether the banner showed Connected and hid again before [targetAtMillis]. */
    fun acknowledgedAndHiddenBefore(targetAtMillis: Long): Boolean {
        val hiddenAt = hiddenAfterConnectedAtMillis ?: return false
        return hiddenAt <= targetAtMillis
    }
}

/** Result of evaluating monotonic banner timing for one reconnect cycle. */
internal sealed interface BannerRecoveryTimingOutcome {
    /** Valid, non-negative monotonic banner timing (fields stay null when not observed). */
    data class Valid(
        val timing: BannerRecoveryTiming,
    ) : BannerRecoveryTimingOutcome

    /** Causally invalid or non-monotonic banner timestamps. */
    data class Invalid(
        val reason: String,
    ) : BannerRecoveryTimingOutcome
}

/**
 * Extracts separate Connected and post-Connected Hidden banner timing at or after [settledRouteAtMillis].
 * Stale pre-edge transitions are ignored; non-monotonic timestamps fail explicitly.
 */
internal fun evaluateBannerRecoveryTiming(
    settledRouteAtMillis: Long,
    samples: List<ConnectivityBannerTimingSample>,
): BannerRecoveryTimingOutcome {
    val relevant = samples.filter { it.recordedAtMillis >= settledRouteAtMillis }
    val connectedIndex = relevant.indexOfFirst { it.phase == PerformancePhase.CONNECTION_BANNER_CONNECTED }
    val connected = relevant.getOrNull(connectedIndex)
    val nextAfterConnected = if (connectedIndex >= 0) relevant.getOrNull(connectedIndex + 1) else null
    val interruptionReason = bannerInterruptionReason(nextAfterConnected)
    val hidden = nextAfterConnected.takeIf { interruptionReason == null }
    val connectedDelay = connected?.let { it.recordedAtMillis - settledRouteAtMillis }
    val displayDuration =
        if (connected != null && hidden != null) {
            hidden.recordedAtMillis - connected.recordedAtMillis
        } else {
            null
        }
    return when {
        interruptionReason != null -> BannerRecoveryTimingOutcome.Invalid(interruptionReason)
        connectedDelay != null && connectedDelay < 0L ->
            BannerRecoveryTimingOutcome.Invalid("Invalid interval: banner connected preceded settled route")
        displayDuration != null && displayDuration < 0L ->
            BannerRecoveryTimingOutcome.Invalid("Invalid interval: banner hide preceded banner connected")
        else ->
            BannerRecoveryTimingOutcome.Valid(
                BannerRecoveryTiming(
                    connectedAtMillis = connected?.recordedAtMillis,
                    hiddenAfterConnectedAtMillis = hidden?.recordedAtMillis,
                    connectedDelayMillis = connectedDelay,
                    connectedDisplayMillis = displayDuration,
                ),
            )
    }
}

private fun bannerInterruptionReason(nextAfterConnected: ConnectivityBannerTimingSample?): String? =
    when {
        nextAfterConnected == null -> null
        nextAfterConnected.phase != PerformancePhase.CONNECTION_BANNER_HIDDEN ->
            "Invalid interval: banner connected was interrupted by ${nextAfterConnected.phase.wireName}"
        !nextAfterConnected.connectedFlashCompleted ->
            "Invalid interval: banner connected was reset to hidden before flash completed"
        else -> null
    }

/** Existing MDK performance counters relevant to reconnect and inbound delivery. */
internal enum class NativeReconnectStage(
    val wireName: String,
) {
    TRANSPORT_ACTIVATION("native_transport_activation"),
    SUBSCRIPTION_REGISTRATION("native_subscription_registration"),
    ACCOUNT_CATCH_UP("native_account_catch_up"),
    ACCOUNT_SYNC("native_account_sync"),
    INBOUND_DELIVERY_PROJECTION("native_inbound_delivery_projection"),
}

/** Non-negative delta for one MDK performance counter across a measured reconnect window. */
internal data class NativeReconnectStageDelta(
    val attempts: Long,
    val successes: Long,
    val failures: Long,
    val durationSumMillis: Long,
)

/**
 * Computes deltas for existing MDK reconnect timing counters between [before] and [after].
 * Unobserved stages (zero attempt delta) or regressed counters stay null (unknown).
 */
internal fun nativeReconnectStageDeltas(
    before: AppPerformanceSnapshotFfi,
    after: AppPerformanceSnapshotFfi,
): Map<NativeReconnectStage, NativeReconnectStageDelta?> =
    mapOf(
        NativeReconnectStage.TRANSPORT_ACTIVATION to
            operationDelta(before.accountTransportActivation, after.accountTransportActivation),
        NativeReconnectStage.SUBSCRIPTION_REGISTRATION to
            operationDelta(before.accountSubscriptionRegistration, after.accountSubscriptionRegistration),
        NativeReconnectStage.ACCOUNT_CATCH_UP to
            operationDelta(before.accountCatchUp, after.accountCatchUp),
        NativeReconnectStage.ACCOUNT_SYNC to
            operationDelta(before.accountSync, after.accountSync),
        NativeReconnectStage.INBOUND_DELIVERY_PROJECTION to
            operationDelta(before.inboundDeliveryProjection, after.inboundDeliveryProjection),
    )

private fun operationDelta(
    before: AppPerformanceOperationSnapshotFfi,
    after: AppPerformanceOperationSnapshotFfi,
): NativeReconnectStageDelta? {
    val monotonic =
        after.attempts >= before.attempts &&
            after.successes >= before.successes &&
            after.failures >= before.failures &&
            after.durationMs.sumMs >= before.durationMs.sumMs
    val attempts = if (monotonic) (after.attempts - before.attempts).toLong() else 0L
    return if (!monotonic || attempts == 0L) {
        null
    } else {
        NativeReconnectStageDelta(
            attempts = attempts,
            successes = (after.successes - before.successes).toLong(),
            failures = (after.failures - before.failures).toLong(),
            durationSumMillis = (after.durationMs.sumMs - before.durationMs.sumMs).toLong(),
        )
    }
}

/** Result of computing the monotonic interval between two observed recovery phases. */
internal sealed interface PhaseIntervalOutcome {
    /** Both phases were independently observed in valid causal order. */
    data class Measured(
        val intervalMillis: Long,
    ) : PhaseIntervalOutcome

    /** At least one phase was not observed for this generation, so the interval stays unknown. */
    data object Unknown : PhaseIntervalOutcome

    /** Both phases were observed, but the end marker preceded the start marker. */
    data class Invalid(
        val reason: String,
    ) : PhaseIntervalOutcome
}

/**
 * Measures the monotonic interval from [startPhase] to [endPhase] within [generation].
 * Missing phases stay [PhaseIntervalOutcome.Unknown]; inverted timestamps fail explicitly
 * instead of passing an upper-bound check as a negative number.
 */
internal fun observedPhaseIntervalMillis(
    samples: List<NotificationNetworkRecoverySample>,
    generation: Long,
    startPhase: PerformancePhase,
    endPhase: PerformancePhase,
): PhaseIntervalOutcome {
    val cycle = samples.filter { it.generation == generation && it.result == PerformanceResult.SUCCESS }
    val start = cycle.firstOrNull { it.phase == startPhase }
    val end = cycle.firstOrNull { it.phase == endPhase }
    if (start == null || end == null) return PhaseIntervalOutcome.Unknown
    val recordedDelta = end.recordedAtMillis - start.recordedAtMillis
    val elapsedDelta = end.elapsedMillis - start.elapsedMillis
    return if (recordedDelta < 0L || elapsedDelta < 0L) {
        PhaseIntervalOutcome.Invalid(
            "Invalid phase interval from ${startPhase.wireName} to ${endPhase.wireName}: " +
                "recordedDelta=$recordedDelta ms, elapsedDelta=$elapsedDelta ms",
        )
    } else {
        PhaseIntervalOutcome.Measured(recordedDelta)
    }
}

/** One monotonic observation of durable storage, chat-list preview, or open conversation visibility. */
internal data class TargetObservation(
    val atMillis: Long,
    val matchesTarget: Boolean,
    val count: Int,
    val offline: Boolean = false,
)

/** Causal origin of a controlled reconnect or route-handoff target message. */
internal sealed interface ReconnectTargetOrigin {
    /** Monotonic start of the total target interval (settled route, fixture send, or transport cut). */
    val totalOriginAtMillis: Long

    /** Monotonic start of the ingest/render budget (equal to [totalOriginAtMillis] unless relay-held). */
    val deliveryBudgetOriginAtMillis: Long

    /** Non-null only for held-relay targets, separating relay hold time from ingest and rendering. */
    val relayHoldMillis: Long?

    /** Returns an error message when the origin's own causal milestones are inverted, or null if valid. */
    fun causalValidationError(): String?

    /** Message sent while offline; budgeted from the settled validated reconnect edge (#3723). */
    data class OfflineHealthy(
        val settledRouteAtMillis: Long,
    ) : ReconnectTargetOrigin {
        override val totalOriginAtMillis: Long = settledRouteAtMillis
        override val deliveryBudgetOriginAtMillis: Long = settledRouteAtMillis
        override val relayHoldMillis: Long? = null

        override fun causalValidationError(): String? = null
    }

    /** Target sent after the relay fixture independently observed reconnect on a healthy relay. */
    data class PostReconnectHealthy(
        val settledRouteAtMillis: Long,
        val relayReconnectedAtMillis: Long,
        val fixtureSentAtMillis: Long,
    ) : ReconnectTargetOrigin {
        override val totalOriginAtMillis: Long = fixtureSentAtMillis
        override val deliveryBudgetOriginAtMillis: Long = fixtureSentAtMillis
        override val relayHoldMillis: Long? = null

        override fun causalValidationError(): String? =
            when {
                relayReconnectedAtMillis < settledRouteAtMillis ->
                    "Invalid interval: relay reconnect preceded settled route"
                fixtureSentAtMillis < relayReconnectedAtMillis ->
                    "Invalid interval: fixture send preceded relay reconnect"
                else -> null
            }
    }

    /** Target sent after reconnect while target-chat recovery is held on the relay fixture. */
    data class PostReconnectHeld(
        val settledRouteAtMillis: Long,
        val relayReconnectedAtMillis: Long,
        val fixtureSentAtMillis: Long,
        val fixtureReleasedAtMillis: Long,
    ) : ReconnectTargetOrigin {
        override val totalOriginAtMillis: Long = fixtureSentAtMillis
        override val deliveryBudgetOriginAtMillis: Long = fixtureReleasedAtMillis
        override val relayHoldMillis: Long = fixtureReleasedAtMillis - fixtureSentAtMillis

        override fun causalValidationError(): String? =
            when {
                relayReconnectedAtMillis < settledRouteAtMillis ->
                    "Invalid interval: relay reconnect preceded settled route"
                fixtureSentAtMillis < relayReconnectedAtMillis ->
                    "Invalid interval: fixture send preceded relay reconnect"
                fixtureReleasedAtMillis < fixtureSentAtMillis ->
                    "Invalid interval: fixture release preceded fixture send"
                else -> null
            }
    }

    /** Target sent after the banner showed Connected and hid while recovery was still underway. */
    data class PostBannerHidden(
        val settledRouteAtMillis: Long,
        val bannerConnectedAtMillis: Long,
        val bannerHiddenAtMillis: Long,
        val fixtureSentAtMillis: Long,
        val fixtureReleasedAtMillis: Long? = null,
    ) : ReconnectTargetOrigin {
        override val totalOriginAtMillis: Long = fixtureSentAtMillis
        override val deliveryBudgetOriginAtMillis: Long = fixtureReleasedAtMillis ?: fixtureSentAtMillis
        override val relayHoldMillis: Long? = fixtureReleasedAtMillis?.let { it - fixtureSentAtMillis }

        override fun causalValidationError(): String? =
            when {
                bannerConnectedAtMillis < settledRouteAtMillis ->
                    "Invalid interval: banner connected preceded settled route"
                bannerHiddenAtMillis < bannerConnectedAtMillis ->
                    "Invalid interval: banner hide preceded banner connected"
                fixtureSentAtMillis < bannerHiddenAtMillis ->
                    "Invalid interval: post-banner send preceded banner hide"
                fixtureReleasedAtMillis != null && fixtureReleasedAtMillis < fixtureSentAtMillis ->
                    "Invalid interval: fixture release preceded fixture send"
                else -> null
            }
    }

    /** Overlapping validated-route handoff with no pending push: cut original transport, observe native reconnect. */
    data class RouteHandoff(
        val originalTransportCutAtMillis: Long,
        val relayReconnectedAtMillis: Long,
        val fixtureSentAtMillis: Long,
    ) : ReconnectTargetOrigin {
        override val totalOriginAtMillis: Long = fixtureSentAtMillis
        override val deliveryBudgetOriginAtMillis: Long = fixtureSentAtMillis
        override val relayHoldMillis: Long? = null

        override fun causalValidationError(): String? =
            when {
                relayReconnectedAtMillis < originalTransportCutAtMillis ->
                    "Invalid interval: handoff reconnect preceded original transport cut"
                fixtureSentAtMillis < relayReconnectedAtMillis ->
                    "Invalid interval: handoff target send preceded relay reconnect"
                else -> null
            }
    }
}

/** Provenance attributing a measured target to the current reconnect or overlapping-route handoff cycle. */
internal sealed interface ReconnectCycleProvenance {
    /** Returns a privacy-safe failure reason when provenance is stale or missing, or null when valid. */
    fun validationError(): String?

    /** Observed recovery generation emitted by [NotificationNetworkRecoveryCoordinator] after the settled edge. */
    data class RecoveryGeneration(
        val observedGeneration: Long,
        val baselineGeneration: Long,
    ) : ReconnectCycleProvenance {
        override fun validationError(): String? =
            if (observedGeneration <= baselineGeneration) {
                "Target was not attributed to an observed recovery generation after the baseline"
            } else {
                null
            }
    }

    /** Observed transport-cut handoff reconnect when overlapping validated routes keep connectivity up (#4947). */
    data class RouteHandoffReconnect(
        val observedConnections: Int,
        val baselineConnections: Int,
        val replacementRouteValidated: Boolean,
    ) : ReconnectCycleProvenance {
        override fun validationError(): String? =
            when {
                !replacementRouteValidated -> "Overlapping handoff lost its replacement validated route"
                observedConnections <= baselineConnections ->
                    "Target was not attributed to an observed native relay reconnect after transport cut"
                else -> null
            }
    }
}

/** Monotonic observations collected for one exact target across durable storage, chat list, and open conversation. */
internal data class ReconnectTargetMeasurement(
    val origin: ReconnectTargetOrigin,
    val provenance: ReconnectCycleProvenance,
    val durableObservations: List<TargetObservation>,
    val chatListObservations: List<TargetObservation>,
    val conversationObservations: List<TargetObservation>,
    val ceilingMillis: Long,
)

/** Privacy-safe monotonic latencies separating relay wait from durable ingest, preview, and conversation render. */
internal data class ReconnectTargetLatency(
    val relayHoldMillis: Long?,
    val durableLatencyMillis: Long,
    val chatListLatencyMillis: Long,
    val conversationLatencyMillis: Long,
    val ingestToChatListMillis: Long?,
    val ingestToConversationMillis: Long?,
)

/** Evaluation result for one exact reconnect or handoff target. */
internal sealed interface ReconnectTargetOutcome {
    /** Exact target arrived once in durable storage, chat-list preview, and open conversation within budget. */
    data class Completed(
        val latency: ReconnectTargetLatency,
    ) : ReconnectTargetOutcome

    /** Failure naming only the violated invariant or timing boundary (never message text or identifiers). */
    data class Failed(
        val reason: String,
    ) : ReconnectTargetOutcome
}

/**
 * Attributes one controlled target to its reconnect cycle, rejects unrelated traffic, duplicates,
 * pre-origin visibility, and causally inverted intervals, and enforces [ReconnectTargetMeasurement.ceilingMillis]
 * from the appropriate monotonic origin (settled route, fixture send, or fixture release).
 */
@Suppress("ReturnCount") // Ordered causal gates keep each failure reason single-purpose and readable.
internal fun evaluateReconnectTarget(measurement: ReconnectTargetMeasurement): ReconnectTargetOutcome {
    measurement.provenance.validationError()?.let { return ReconnectTargetOutcome.Failed(it) }
    measurement.origin.causalValidationError()?.let { return ReconnectTargetOutcome.Failed(it) }
    val budgetOrigin = measurement.origin.deliveryBudgetOriginAtMillis
    val durableAt =
        extractExactObservation(measurement.durableObservations, budgetOrigin, "durable store")
            .getOrElse { return ReconnectTargetOutcome.Failed(it) }
    val chatListAt =
        extractExactObservation(measurement.chatListObservations, budgetOrigin, "chat-list preview")
            .getOrElse { return ReconnectTargetOutcome.Failed(it) }
    val conversationAt =
        extractExactObservation(measurement.conversationObservations, budgetOrigin, "open conversation")
            .getOrElse { return ReconnectTargetOutcome.Failed(it) }
    val durableLatency = durableAt - budgetOrigin
    val chatListLatency = chatListAt - budgetOrigin
    val conversationLatency = conversationAt - budgetOrigin
    val ingestToChatList = (chatListAt - durableAt).takeIf { it >= 0L }
    val ingestToConversation = (conversationAt - durableAt).takeIf { it >= 0L }
    val invalid =
        when {
            durableLatency < 0L -> "Invalid interval: durable arrival preceded target origin"
            chatListLatency < 0L -> "Invalid interval: chat-list preview preceded target origin"
            conversationLatency < 0L -> "Invalid interval: open conversation preceded target origin"
            durableLatency > measurement.ceilingMillis ->
                "Durable store took $durableLatency ms, over ${measurement.ceilingMillis} ms"
            chatListLatency > measurement.ceilingMillis ->
                "Chat-list preview took $chatListLatency ms, over ${measurement.ceilingMillis} ms"
            conversationLatency > measurement.ceilingMillis ->
                "Open conversation took $conversationLatency ms, over ${measurement.ceilingMillis} ms"
            else -> null
        }
    return invalid?.let(ReconnectTargetOutcome::Failed)
        ?: ReconnectTargetOutcome.Completed(
            ReconnectTargetLatency(
                relayHoldMillis = measurement.origin.relayHoldMillis,
                durableLatencyMillis = durableLatency,
                chatListLatencyMillis = chatListLatency,
                conversationLatencyMillis = conversationLatency,
                ingestToChatListMillis = ingestToChatList,
                ingestToConversationMillis = ingestToConversation,
            ),
        )
}

private sealed interface ExactObservationResult {
    data class Observed(
        val atMillis: Long,
    ) : ExactObservationResult

    data class Invalid(
        val reason: String,
    ) : ExactObservationResult
}

private inline fun ExactObservationResult.getOrElse(onInvalid: (String) -> Nothing): Long =
    when (this) {
        is ExactObservationResult.Observed -> atMillis
        is ExactObservationResult.Invalid -> onInvalid(reason)
    }

/** Accepts only exact target observations at or after [originAtMillis], rejecting unrelated traffic and duplicates. */
private fun extractExactObservation(
    observations: List<TargetObservation>,
    originAtMillis: Long,
    surface: String,
): ExactObservationResult {
    val matching = observations.filter { it.matchesTarget }
    val beforeOrigin = { observation: TargetObservation ->
        observation.offline || observation.atMillis < originAtMillis
    }
    val firstExact = matching.firstOrNull { !beforeOrigin(it) && it.count == 1 }
    return when {
        matching.any { beforeOrigin(it) && it.count > 0 } ->
            ExactObservationResult.Invalid("Target was observed in $surface before its causal origin")
        matching.any { it.count > 1 } ->
            ExactObservationResult.Invalid("Target was observed more than once in $surface")
        firstExact == null ->
            ExactObservationResult.Invalid("Target never appeared in $surface")
        else -> ExactObservationResult.Observed(firstExact.atMillis)
    }
}
