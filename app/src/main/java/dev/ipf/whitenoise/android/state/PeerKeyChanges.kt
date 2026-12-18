package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A hint to reload visible surfaces. MDK remains the only store of keys and decisions. */
internal class PeerKeyChanges {
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    /** Also refresh when a stream resumes after a missed event. */
    fun invalidate() = revision.update { it + 1 }
}

/** Labels can be reused after sign-out, so bind a decision to both identities and a runtime. */
internal data class PeerKeyOwner(
    val label: String,
    val id: String,
    val generation: Int,
)

/** Exclude signed-out accounts and outgoing routes during an account switch. */
internal fun WhiteNoiseAppState.peerKeyOwner(label: String?): PeerKeyOwner? {
    if (label == null || label != activeAccountRef) return null
    return accounts
        .singleOrNull { it.label == label && it.isSignedInSigningAccount() }
        ?.let { PeerKeyOwner(label, it.accountIdHex, runtimeGeneration) }
}

/** A Welcome or Commit alert can outlive its contact's pins. Only a current pin can conflict with the invite. */
internal fun PeerPqKeyAlertFfi.blocksInvite(group: String): Boolean = groupIdHex == group && pinnedPqKeyHashHex != null

/** A profile shows the contact across chats. In a chat, a held invite takes priority over other alerts. */
internal fun List<PeerPqKeyAlertFfi>.noticeFor(
    group: String?,
    peer: String?,
): PeerKeyNotice? {
    val matching =
        filter {
            if (group == null) {
                it.accountIdHex == peer
            } else {
                it.groupIdHex == group ||
                    (it.groupIdHex == null && it.accountIdHex == peer)
            }
        }
    // Review must reach the contact blocking Accept before a residual alert for someone else.
    val candidates = if (group == null) matching else matching.filter { it.blocksInvite(group) }.ifEmpty { matching }
    val alert =
        candidates.firstOrNull { it.source == PeerPqKeyAlertSourceFfi.WELCOME }
            ?: candidates.firstOrNull { group != null && it.groupIdHex == group }
            ?: candidates.firstOrNull() ?: return null
    return noticeForAlert(alert)
}

/** MDK dismisses all matching observations, including ones from other groups. Do not strand a held invite. */
private fun List<PeerPqKeyAlertFfi>.noticeForAlert(alert: PeerPqKeyAlertFfi): PeerKeyNotice {
    val held =
        any {
            it.source != PeerPqKeyAlertSourceFfi.COMMIT &&
                it.accountIdHex == alert.accountIdHex &&
                it.observedPqKeyHashHex == alert.observedPqKeyHashHex
        }
    return PeerKeyNotice(alert, held)
}

/** Avoid dismissing a pending invite, even if MDK re-reported the other leaf as a Commit. */
internal suspend fun List<PeerPqKeyAlertFfi>.reviewableNotice(
    group: String?,
    peer: String?,
    joined: suspend (String) -> Boolean,
): PeerKeyNotice? {
    val notice = noticeFor(group, peer) ?: return null
    return notice.copy(held = notice.held || !canHideObservation(notice.alert, joined))
}

/** Dismiss affects all matching groups. Treat a missing or unreadable group as unverified. */
private suspend fun List<PeerPqKeyAlertFfi>.canHideObservation(
    alert: PeerPqKeyAlertFfi,
    joined: suspend (String) -> Boolean,
): Boolean =
    filter {
        it.accountIdHex == alert.accountIdHex && it.observedPqKeyHashHex == alert.observedPqKeyHashHex
    }.all {
        val id = it.groupIdHex
        it.source == PeerPqKeyAlertSourceFfi.COMMIT &&
            id != null &&
            runCatchingCancellable { joined(id) }.getOrDefault(false)
    }

/** Whether dismissal could prevent the user from ever resolving an invitation. */
internal data class PeerKeyNotice(
    val alert: PeerPqKeyAlertFfi,
    val held: Boolean,
)

/** A separate choice prevents cancellation or hiding a prompt from granting trust. */
internal enum class PeerKeyDecision { CONFIRM, DISMISS }

/** Recheck the entire observation after the dialog, including a missing key and the old pin. */
internal suspend fun PeerKeyNotice.decide(
    choice: PeerKeyDecision,
    stillOwns: () -> Boolean,
    read: suspend () -> List<PeerPqKeyAlertFfi>,
    joined: suspend (String) -> Boolean = { false },
    write: suspend (String, String?) -> Unit,
): Boolean {
    if (!stillOwns()) return false
    val latest = read()
    val allowed =
        alert in latest &&
            (choice == PeerKeyDecision.CONFIRM || (!held && latest.canHideObservation(alert, joined)))
    currentCoroutineContext().ensureActive()
    val current = allowed && stillOwns()
    if (current) write(alert.accountIdHex, alert.observedPqKeyHashHex)
    return current
}

/** An unavailable group can still be reviewed. It just cannot be permanently hidden. */
internal suspend fun WhiteNoiseAppState.peerKeyNotice(
    owner: PeerKeyOwner,
    group: String?,
    peer: String?,
) = marmotIo {
    val notice =
        peerPqKeyAlerts(owner.label).reviewableNotice(group, peer) { id ->
            !groupDetails(owner.label, id).group.pendingConfirmation
        } ?: return@marmotIo null
    val identity = npub(notice.alert.accountIdHex)
    check(!identity.isNullOrBlank())
    notice to identity
}

/** Use one runtime for both calls and never retry a trust decision on a replacement runtime. */
internal suspend fun WhiteNoiseAppState.resolvePeerKey(
    owner: PeerKeyOwner,
    notice: PeerKeyNotice,
    choice: PeerKeyDecision,
): Boolean =
    marmotIo {
        notice.decide(
            choice,
            stillOwns = { peerKeyOwner(owner.label) == owner },
            read = { peerPqKeyAlerts(owner.label) },
            joined = { id -> !groupDetails(owner.label, id).group.pendingConfirmation },
            write = { peer, hash ->
                when (choice) {
                    PeerKeyDecision.CONFIRM -> confirmPeerPqKey(owner.label, peer, hash)
                    PeerKeyDecision.DISMISS -> dismissPeerPqKeyAlert(owner.label, peer, hash)
                }
            },
        )
    }
