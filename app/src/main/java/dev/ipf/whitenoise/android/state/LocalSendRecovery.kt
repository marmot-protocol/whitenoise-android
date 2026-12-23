package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val LOCAL_SEND_LOG_GROUP_LENGTH = 8

/** Timing bounds for polling MDK's local-send ledger while waiting for engine ownership off-lock. */
internal object NotificationReplyHandoffTiming {
    @Volatile
    var timeoutMillis: Long = FORWARD_PUBLISH_ADMISSION_MILLIS

    @Volatile
    var pollMillis: Long = FORWARD_PUBLISH_STATUS_POLL_MILLIS
}

/** Result of locked native admission and off-lock engine-ownership polling for one notification reply. */
internal sealed interface NotificationReplyAdmission {
    data object Admitted : NotificationReplyAdmission

    data class Accepted(
        val summary: SendSummaryFfi,
    ) : NotificationReplyAdmission

    data object BlockedByAppLock : NotificationReplyAdmission

    data object Indeterminate : NotificationReplyAdmission

    data object Rejected : NotificationReplyAdmission
}

/** Adapts local ownership to the existing pending UI without claiming relay delivery. */
internal fun pendingLocalSend(messageIds: List<String> = emptyList()): SendSummaryFfi =
    SendSummaryFfi(0u, messageIds, SendAcceptDispositionFfi.ACCEPTED_PENDING, SendMaintenanceDispositionFfi.READY)

/** Whether MDK refused this token permanently, including a send fenced by new membership. */
internal val LocalSendStatusFfi?.isTerminalLocalSendFailure: Boolean
    get() = this == LocalSendStatusFfi.Rejected || this == LocalSendStatusFfi.RefusedNewMembers

/** Queries native ownership before a retry; no Android send ledger is introduced. */
internal fun MarmotInterface.recoveredLocalSend(
    account: String,
    group: String,
    token: String,
): SendSummaryFfi? {
    val status = localSendStatus(account, group, token)
    check(!status.isTerminalLocalSendFailure) { "local submission rejected; a new deliberate submission is required" }
    return status.acceptedLocalSendSummary()
}

/** Returns an accepted submission with its original event ID at every stage of delivery. */
internal fun LocalSendStatusFfi?.acceptedLocalSendSummary(): SendSummaryFfi? =
    when (this) {
        is LocalSendStatusFfi.Completed -> summary
        is LocalSendStatusFfi.Queued -> pendingLocalSend(listOf(messageIdHex))
        is LocalSendStatusFfi.EngineOwned -> pendingLocalSend(listOf(messageIdHex))
        LocalSendStatusFfi.Rejected, LocalSendStatusFfi.RefusedNewMembers, null -> null
    }

/** Returns an accepted send summary only once MDK's engine owns or completed it, never while queued. */
internal fun LocalSendStatusFfi?.engineOwnedLocalSendSummary(): SendSummaryFfi? =
    when (this) {
        is LocalSendStatusFfi.Completed -> summary
        is LocalSendStatusFfi.EngineOwned -> pendingLocalSend(listOf(messageIdHex))
        is LocalSendStatusFfi.Queued, LocalSendStatusFfi.Rejected, LocalSendStatusFfi.RefusedNewMembers, null -> null
    }

/** Reads one token's local-send status via [runCatchingCancellable] so cancellation always propagates. */
internal suspend fun WhiteNoiseAppState.readLocalSendStatus(
    account: String,
    group: String,
    clientToken: String,
): Result<LocalSendStatusFfi?> =
    runCatchingCancellable {
        marmotIo { localSendStatus(account, group, clientToken) }
    }.onFailure {
        appStateDebug(it) {
            "notification reply token probe failed for group=${group.take(LOCAL_SEND_LOG_GROUP_LENGTH)}: " +
                it.readableMessage()
        }
    }

/** True only when MDK answers that it never took [clientToken] or has refused it for good. */
internal suspend fun WhiteNoiseAppState.isLocalSendKnownUnsent(
    account: String,
    group: String,
    clientToken: String,
): Boolean =
    readLocalSendStatus(account, group, clientToken)
        .fold(onSuccess = { it == null || it.isTerminalLocalSendFailure }, onFailure = { false })

/** Polls MDK's local-send ledger off-lock until the engine owns or rejects a queued notification reply. */
internal suspend fun WhiteNoiseAppState.awaitNotificationReplyEngineOwnership(
    account: String,
    group: String,
    clientToken: String,
): NotificationReplyAdmission =
    withTimeoutOrNull(NotificationReplyHandoffTiming.timeoutMillis) {
        var settled: NotificationReplyAdmission? = null
        while (settled == null) {
            val probe = readLocalSendStatus(account, group, clientToken)
            val status = probe.getOrNull()
            settled =
                when {
                    probe.isFailure -> null
                    status.isTerminalLocalSendFailure -> NotificationReplyAdmission.Rejected
                    else -> status.engineOwnedLocalSendSummary()?.let(NotificationReplyAdmission::Accepted)
                }
            if (settled == null) delay(NotificationReplyHandoffTiming.pollMillis)
        }
        settled
    } ?: NotificationReplyAdmission.Indeterminate
