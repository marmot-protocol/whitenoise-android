package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi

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
