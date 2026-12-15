package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi

/** Correlation for one in-flight UI revision; the content and durable outbox remain MDK-owned. */
@Immutable
data class DurablePendingEditIntent(
    val originalClientToken: String,
    val editClientToken: String,
)

internal typealias PendingMessageEditPublisher = suspend (String, String, String, String, String) -> SendSummaryFfi

/** A finished native admission can still represent queued publication, rather than delivery. */
internal fun OptimisticEdit.withNativeEditStatus(status: LocalSendStatusFfi?): OptimisticEdit =
    when (status) {
        is LocalSendStatusFfi.Completed -> {
            val publicationStatus =
                if (status.summary.acceptDisposition == SendAcceptDispositionFfi.PUBLISHED) {
                    MessageStatus.Sent
                } else {
                    MessageStatus.Pending
                }
            copy(
                status = publicationStatus,
                nativeEditMessageId = status.summary.messageIds.firstOrNull() ?: nativeEditMessageId,
            )
        }
        is LocalSendStatusFfi.Queued, is LocalSendStatusFfi.EngineOwned -> copy(status = MessageStatus.Pending)
        LocalSendStatusFfi.Rejected, LocalSendStatusFfi.RefusedNewMembers ->
            copy(
                status = MessageStatus.Failed,
                nativeRevisionRejected = true,
            )
        else -> this
    }

/** Recovers ambiguous admission using the same edit token, never by resending the original message. */
internal suspend fun MarmotInterface.admitPendingMessageEdit(
    account: String,
    group: String,
    intent: DurablePendingEditIntent,
    text: String,
): SendSummaryFfi =
    admitLocalSend(account, group, intent.editClientToken) {
        editLocalMessageWithClientToken(account, group, intent.originalClientToken, text, intent.editClientToken)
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
