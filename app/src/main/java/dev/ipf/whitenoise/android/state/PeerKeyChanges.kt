package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor

/** Cache key pairing an account/runtime owner with one peer-key invalidation revision. */
internal data class PeerKeyAlertsKey(
    val owner: PeerKeyOwner,
    val revision: Long,
)

/** Shared in-flight alert read for one [PeerKeyAlertsKey]. */
private class PeerKeyAlertsFlight(
    key: PeerKeyAlertsKey,
    deferred: CompletableDeferred<PeerKeyReadResult<List<PeerPqKeyAlertFfi>>>,
) {
    val key: PeerKeyAlertsKey = key
    val deferred: CompletableDeferred<PeerKeyReadResult<List<PeerPqKeyAlertFfi>>> = deferred
    var waiters: Int = 1
    var superseded: Boolean = false
    var job: Job? = null
}

/** A hint to reload visible surfaces. MDK remains the only store of keys and decisions. */
internal class PeerKeyChanges {
    private val revision = MutableStateFlow(0L)
    private val lock = Any()
    private var activeFlight: PeerKeyAlertsFlight? = null
    val changes = revision.asStateFlow()

    /** Also refresh when a stream resumes after a missed event, settling any superseded in-flight read. */
    fun invalidate() {
        val superseded =
            synchronized(lock) {
                revision.update { it + 1 }
                val prior = activeFlight
                activeFlight = null
                if (prior != null && !prior.deferred.isCompleted) {
                    prior.superseded = true
                    prior to prior.job
                } else {
                    null
                }
            }
        if (superseded != null) {
            superseded.first.deferred.complete(PeerKeyReadResult.Unavailable)
            superseded.second?.cancel()
        }
    }

    /**
     * Shares one in-flight bounded alert read per `(owner, revision)` across concurrent observers, cancelling the
     * shared read only when every waiter leaves or [invalidate] supersedes it. Settled results are never cached.
     */
    internal suspend fun readAlerts(
        owner: PeerKeyOwner,
        revision: Long,
        runtimeReady: () -> Boolean,
        load: suspend () -> PeerKeyReadResult<List<PeerPqKeyAlertFfi>>,
    ): PeerKeyReadResult<List<PeerPqKeyAlertFfi>> {
        currentCoroutineContext().ensureActive()
        val acquired =
            if (runtimeReady() && this.revision.value == revision) {
                acquireFlight(PeerKeyAlertsKey(owner, revision))
            } else {
                null
            }
        val (flight, started) = acquired ?: return PeerKeyReadResult.Unavailable
        if (started) {
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Main.immediate
            val job = launchSharedAlertRead(flight, dispatcher, load)
            bindFlightJob(flight, job)
        }
        val outcome =
            try {
                flight.deferred.await()
            } finally {
                releaseFlight(flight)
            }
        return if (!runtimeReady() || this.revision.value != revision) PeerKeyReadResult.Unavailable else outcome
    }

    /** Joins an existing in-flight read for [key], or creates a fresh one if [key]'s revision is still current. */
    private fun acquireFlight(key: PeerKeyAlertsKey): Pair<PeerKeyAlertsFlight, Boolean>? =
        synchronized(lock) {
            if (revision.value != key.revision) return null
            val existing = activeFlight
            if (existing != null && existing.key == key && !existing.deferred.isCompleted) {
                existing.waiters++
                existing to false
            } else {
                val created = PeerKeyAlertsFlight(key, CompletableDeferred())
                activeFlight = created
                created to true
            }
        }

    /** Runs [load] on an independent supervised scope so one cancelling waiter cannot abort sibling waiters. */
    @Suppress("TooGenericExceptionCaught") // Rethrows via deferred so all awaiting observers receive Errors too.
    private fun launchSharedAlertRead(
        flight: PeerKeyAlertsFlight,
        dispatcher: ContinuationInterceptor,
        load: suspend () -> PeerKeyReadResult<List<PeerPqKeyAlertFfi>>,
    ): Job =
        CoroutineScope(SupervisorJob() + dispatcher).launch {
            var failedWith: Throwable? = null
            try {
                val result = load()
                val settled =
                    synchronized(lock) {
                        if (activeFlight === flight) activeFlight = null
                        if (flight.superseded || revision.value != flight.key.revision) {
                            PeerKeyReadResult.Unavailable
                        } else {
                            result
                        }
                    }
                flight.deferred.complete(settled)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                failedWith = error
                clearFlightIfCurrent(flight)
                flight.deferred.completeExceptionally(error)
            } finally {
                clearFlightIfCurrent(flight)
                if (!flight.deferred.isCompleted && failedWith == null) {
                    flight.deferred.complete(PeerKeyReadResult.Unavailable)
                }
            }
        }

    /** Attaches [job] to [flight] and cancels it immediately if superseded or abandoned before binding. */
    private fun bindFlightJob(
        flight: PeerKeyAlertsFlight,
        job: Job,
    ) {
        val cancelNow =
            synchronized(lock) {
                flight.job = job
                flight.superseded || (!flight.deferred.isCompleted && flight.waiters == 0)
            }
        if (cancelNow) job.cancel()
    }

    /** Decrements waiters for [flight] and settles/cancels an unsettled shared read once no waiters remain. */
    private fun releaseFlight(flight: PeerKeyAlertsFlight) {
        val abandoned =
            synchronized(lock) {
                flight.waiters = (flight.waiters - 1).coerceAtLeast(0)
                if (flight.waiters == 0 && !flight.deferred.isCompleted) {
                    flight.superseded = true
                    if (activeFlight === flight) activeFlight = null
                    flight to flight.job
                } else {
                    null
                }
            }
        if (abandoned != null) {
            abandoned.first.deferred.complete(PeerKeyReadResult.Unavailable)
            abandoned.second?.cancel()
        }
    }

    /** Drops [flight] from the single-entry cache if it is still the active slot. */
    private fun clearFlightIfCurrent(flight: PeerKeyAlertsFlight) {
        synchronized(lock) {
            if (activeFlight === flight) activeFlight = null
        }
    }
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

/** Whether [owner]'s identity is still signed in and no account has been wiped since, active or not. */
private fun WhiteNoiseAppState.peerKeyOwnerSignedIn(owner: PeerKeyOwner): Boolean =
    runtimeGeneration == owner.generation &&
        accounts.any {
            it.label == owner.label && it.accountIdHex == owner.id && it.isSignedInSigningAccount()
        }

/** A Welcome or Commit alert can outlive its contact's pins. Only a current pin can conflict with the invite. */
internal fun PeerPqKeyAlertFfi.blocksInvite(group: String): Boolean = groupIdHex == group && pinnedPqKeyHashHex != null

/**
 * A profile shows the contact across chats, including alerts about inviting them again. A chat shows only alerts
 * recorded in that [group], whoever its members are. There, a held invite takes priority over other alerts.
 */
internal fun List<PeerPqKeyAlertFfi>.noticeFor(
    group: String?,
    peer: String?,
): PeerKeyNotice? {
    val matching = filter { if (group == null) it.accountIdHex == peer else it.groupIdHex == group }
    // Review must reach the contact blocking Accept before a residual alert for someone else.
    val candidates = if (group == null) matching else matching.filter { it.blocksInvite(group) }.ifEmpty { matching }
    val alert =
        candidates.firstOrNull { it.source == PeerPqKeyAlertSourceFfi.WELCOME }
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
            runCatchingCancellable { joined(id) }
                .onFailure { failure -> if (failure is Error) throw failure }
                .getOrDefault(false)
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

/** Resolves the highest-priority reviewable notice and npub from an already-loaded [alerts] snapshot. */
internal suspend fun WhiteNoiseAppState.peerKeyNoticeFromAlerts(
    owner: PeerKeyOwner,
    alerts: List<PeerPqKeyAlertFfi>,
    group: String?,
    peer: String?,
): Pair<PeerKeyNotice, String>? =
    marmotIo {
        val notice =
            alerts.reviewableNotice(group, peer) { id ->
                !groupDetails(owner.label, id).group.pendingConfirmation
            } ?: return@marmotIo null
        val identity = npub(notice.alert.accountIdHex)
        check(!identity.isNullOrBlank())
        notice to identity
    }

/**
 * Applies a choice made on the active account. Admission needs [owner] to be active at the tap. Later checks need only
 * the same signed-in identity on the same runtime, so switching accounts still finishes the choice while signing out
 * or wiping blocks the write. Both calls use one runtime and a trust decision never retries on a replacement.
 */
internal suspend fun WhiteNoiseAppState.resolvePeerKey(
    owner: PeerKeyOwner,
    notice: PeerKeyNotice,
    choice: PeerKeyDecision,
): Boolean {
    if (peerKeyOwner(owner.label) != owner) return false
    val runtime = marmotOrNull() ?: return false
    return marmotIo {
        notice.decide(
            choice,
            stillOwns = { this === runtime && marmotOrNull() === runtime && peerKeyOwnerSignedIn(owner) },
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
}
