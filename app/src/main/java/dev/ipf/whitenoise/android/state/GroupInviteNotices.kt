package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppExpiredInvitationFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PendingWelcomeDeliveryFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean

/** One Welcome MDK still owes a recipient, reduced to what Members may say: whether relays refused it for size. */
internal data class PendingWelcomeRecord(
    val groupIdHex: String,
    val recipientHex: String,
    val sizeRefused: Boolean,
    val recordedAt: Long,
)

/** Projects MDK's pending Welcome without its message id or size bucket, which Members never shows. */
internal fun PendingWelcomeDeliveryFfi.toRecord(): PendingWelcomeRecord =
    PendingWelcomeRecord(groupIdHex, recipientHex, sizeRefused = sizeClass != null, recordedAt = recordedAt.toLong())

/** One expired invitation custody record: the dismissal key, the invitee and when the hosted group data lapsed. */
internal data class ExpiredInviteRecord(
    val custodyId: String,
    val groupIdHex: String,
    val inviteeHex: String,
    val ownDevice: Boolean,
    val availableUntil: Long,
)

/** Projects MDK's expired invitation without key package, commit, epoch or leaf details. */
internal fun AppExpiredInvitationFfi.toRecord(): ExpiredInviteRecord =
    ExpiredInviteRecord(custodyId, groupIdHex, inviteeAccountIdHex, isOwnDevice, availableUntil.toLong())

/** Every pending Welcome for one recipient in the open group: refused for size if any was, newest time recorded. */
internal data class PendingWelcome(
    val recipientHex: String,
    val sizeRefused: Boolean,
    val recordedAt: Long,
)

/**
 * Every expired invitation custody record for one invitee in the open group. [availableUntil] is the latest deadline
 * among them: a Welcome created at or after it belongs to a newer invitation.
 */
internal data class ExpiredInvite(
    val inviteeHex: String,
    val custodyIds: List<String>,
    val ownDevice: Boolean,
    val availableUntil: Long,
)

/** What a member row adds beyond the delivery note from [GroupInviteDeliveries]. */
internal sealed interface GroupInviteNotice {
    /** A legacy Welcome MDK still retries; [sizeRefused] when every relay refused it for size. */
    data class WelcomePending(
        val sizeRefused: Boolean,
    ) : GroupInviteNotice

    /** The invitation expired before the invitee joined; [custodyIds] are dismissed together. */
    data class Expired(
        val custodyIds: List<String>,
    ) : GroupInviteNotice
}

/** This group's pending Welcomes, one per recipient. MDK's query is account-wide, so the group is filtered here. */
internal fun currentPendingWelcomes(
    records: List<PendingWelcomeRecord>,
    groupIdHex: String,
): Map<String, PendingWelcome> =
    records
        .filter { it.groupIdHex.equals(groupIdHex, ignoreCase = true) }
        .groupBy { recipientKey(it.recipientHex) }
        .mapValues { (_, welcomes) ->
            PendingWelcome(
                recipientHex = welcomes.first().recipientHex,
                sizeRefused = welcomes.any { it.sizeRefused },
                recordedAt = welcomes.maxOf { it.recordedAt },
            )
        }

/** This group's expired invitations, one per invitee, filtered again in case MDK widens the group-scoped query. */
internal fun currentExpiredInvites(
    records: List<ExpiredInviteRecord>,
    groupIdHex: String,
): Map<String, ExpiredInvite> =
    records
        .filter { it.groupIdHex.equals(groupIdHex, ignoreCase = true) }
        .groupBy { recipientKey(it.inviteeHex) }
        .mapValues { (_, expired) ->
            ExpiredInvite(
                inviteeHex = expired.first().inviteeHex,
                custodyIds = expired.map { it.custodyId }.distinct(),
                ownDevice = expired.any { it.ownDevice },
                availableUntil = expired.maxOf { it.availableUntil },
            )
        }

/**
 * Whether a newer invitation replaced [expired]: a delivery or pending Welcome for the same invitee created at or
 * after its deadline. The expired invitation's own Welcome was created before that deadline, so it never qualifies.
 * MDK normally retires the record when the invitee is removed; this guards a record that outlived the removal.
 */
internal fun isSuperseded(
    expired: ExpiredInvite,
    deliveries: Map<String, InviteDeliveryRecord>,
    pending: Map<String, PendingWelcome>,
): Boolean {
    val key = recipientKey(expired.inviteeHex)
    val newest = maxOf(deliveries[key]?.createdAt ?: 0L, pending[key]?.recordedAt ?: 0L)
    return newest > 0L && newest >= expired.availableUntil
}

/**
 * The notice a rostered member's row shows. Your own row never gets one. An expired invitation that no newer one
 * superseded is terminal and wins over any delivery note and over a pending roster change, because removing them is
 * its remedy. A delivery record suppresses a pending Welcome, since its note already covers it; only a legacy Welcome
 * without a record shows as pending.
 */
internal fun memberInviteNotice(
    deliveries: Map<String, InviteDeliveryRecord>,
    notices: GroupInviteNotices?,
    memberIdHex: String,
    isSelf: Boolean,
    mutationPending: Boolean,
): GroupInviteNotice? {
    if (notices == null || isSelf) return null
    val key = recipientKey(memberIdHex)
    val expired = notices.expired[key]
    return when {
        expired != null && !expired.ownDevice && !isSuperseded(expired, deliveries, notices.pending) ->
            GroupInviteNotice.Expired(expired.custodyIds)
        mutationPending || key in deliveries -> null
        else -> notices.pending[key]?.let { GroupInviteNotice.WelcomePending(it.sizeRefused) }
    }
}

/** Why an expired invitation is listed below the roster instead of on a member row. */
internal enum class ExpiredInviteRowKind {
    /** An invitation to another device of this account. */
    OWN_DEVICE,

    /** The invitee is no longer on the roster. */
    OFF_ROSTER,

    /** A newer invitation to the same invitee replaced it; the member row shows that one. */
    SUPERSEDED,
}

/** One expired invitation listed below the roster, keyed by its invitee. */
internal data class ExpiredInviteRow(
    val key: String,
    val inviteeHex: String,
    val kind: ExpiredInviteRowKind,
)

/** Where each expired invitation shows its Dismiss action: on a member row, or on its own row below the roster. */
internal data class ExpiredInvitePlacement(
    val onRoster: Set<String>,
    val belowRoster: List<ExpiredInviteRow>,
) {
    /** Invitees with a Dismiss action on Members; the overview notice counts exactly these. */
    val count: Int get() = onRoster.size + belowRoster.size

    companion object {
        /** No expired invitations to show. */
        val EMPTY = ExpiredInvitePlacement(emptySet(), emptyList())
    }
}

/**
 * Places each expired invitation exactly once, matching [memberInviteNotice]. An invitee who was on the roster at the
 * read but is off it now left after it; MDK retires that record on removal, so it waits for the read the roster change
 * starts instead of flashing below the roster. [selfIdHex] routes your own account's entry to the own-device row.
 */
internal fun expiredInvitePlacement(
    notices: GroupInviteNotices?,
    deliveries: Map<String, InviteDeliveryRecord>,
    rosterIds: Collection<String>,
    selfIdHex: String?,
): ExpiredInvitePlacement {
    if (notices == null || notices.expired.isEmpty()) return ExpiredInvitePlacement.EMPTY
    val roster = rosterIds.mapTo(HashSet(), ::recipientKey)
    val self = selfIdHex?.takeIf { it.isNotBlank() }?.let(::recipientKey)
    val onRoster = HashSet<String>()
    val below = ArrayList<ExpiredInviteRow>()
    notices.expired.toSortedMap().forEach { (key, expired) ->
        val kind =
            when {
                expired.ownDevice || key == self -> ExpiredInviteRowKind.OWN_DEVICE
                isSuperseded(expired, deliveries, notices.pending) -> ExpiredInviteRowKind.SUPERSEDED
                key in roster -> null
                key in notices.rosterAtExpiredRead -> return@forEach
                else -> ExpiredInviteRowKind.OFF_ROSTER
            }
        if (kind == null) onRoster += key else below += ExpiredInviteRow(key, expired.inviteeHex, kind)
    }
    return ExpiredInvitePlacement(onRoster, below)
}

/**
 * Whether [event] can change this account's pending Welcomes in [groupIdHex]: a Welcome became pending, or an
 * invitation's delivery settled. Expired invitations have no MDK event, so nothing here triggers that read.
 */
internal fun MarmotEventFfi.changesPendingWelcomes(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    when (this) {
        is MarmotEventFfi.WelcomeDeliveryPending ->
            accountLabel == accountRef && this.groupIdHex.equals(groupIdHex, ignoreCase = true)
        is MarmotEventFfi.InviteDeliveryChanged ->
            accountLabel == accountRef && delivery.groupIdHex.equals(groupIdHex, ignoreCase = true)
        else -> false
    }

/** How a dismissal ended. */
internal enum class ExpiredInviteDismissal {
    /** MDK no longer lists any of the invitee's dismissed records. */
    DISMISSED,

    /** A dismissed record is still listed, or the re-read failed; the row stays and can be dismissed again. */
    FAILED,

    /** The account, group or runtime changed, so the result belongs to nobody and is not reported. */
    ABANDONED,
}

/**
 * Runs one read at a time. [request] joins a read already waiting to start, so a burst of triggers costs one read
 * after the current one; [await] always waits for a read that starts after it was called.
 */
private class SingleFlightRead(
    private val read: suspend () -> Unit,
) {
    private val lock = Mutex()
    private val waiting = AtomicBoolean(false)

    /** Ensures a read starts after this call without queueing more than one; may return before it runs. */
    suspend fun request() {
        if (!waiting.compareAndSet(false, true)) return
        try {
            lock.lock()
        } catch (cancel: CancellationException) {
            waiting.set(false)
            throw cancel
        }
        try {
            waiting.set(false)
            read()
        } finally {
            lock.unlock()
        }
    }

    /** Reads after any read in progress and returns once this read finished. */
    suspend fun await() {
        lock.lock()
        try {
            read()
        } finally {
            lock.unlock()
        }
    }
}

/**
 * Mirrors MDK's pending Welcomes and expired invitations for one group of one account. MDK owns both durably,
 * including dismissals. The two reads run under separate locks, so a pending read held behind MDK's sign-in check
 * never delays the group-scoped expired read or a dismissal. Nothing is published once [owns] says the account, group
 * or runtime has moved on, and a failed advisory read keeps what is shown.
 */
@Stable
internal class GroupInviteNotices(
    val accountRef: String,
    val groupIdHex: String,
    private val readPending: suspend () -> List<PendingWelcomeRecord>,
    private val readExpired: suspend () -> List<ExpiredInviteRecord>,
    private val dismissCustody: suspend (custodyId: String) -> Unit,
    private val rosterIds: () -> Collection<String> = { emptyList() },
    val owns: () -> Boolean,
) {
    /** This group's pending Welcomes keyed by recipient. */
    var pending by mutableStateOf<Map<String, PendingWelcome>>(emptyMap())
        private set

    /** This group's expired invitations keyed by invitee. */
    var expired by mutableStateOf<Map<String, ExpiredInvite>>(emptyMap())
        private set

    /** The roster when [expired] was read, so someone removed since waits for the next read (see placement). */
    var rosterAtExpiredRead by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Invitee keys whose dismissal is in flight; their Dismiss action is disabled until it ends. */
    var dismissing by mutableStateOf<Set<String>>(emptySet())
        private set

    private val pendingReads = SingleFlightRead(::readPendingOnce)
    private val expiredReads = SingleFlightRead(::readExpiredOnce)

    /** Re-reads pending Welcomes and returns after that read; never waits on the expired read. */
    suspend fun refreshPending() = pendingReads.await()

    /** Re-reads expired invitations and returns after that read; never waits on the pending read. */
    suspend fun refreshExpired() = expiredReads.await()

    /** Asks for both reads concurrently, each joining a read of its kind already waiting. */
    suspend fun requestAll() =
        coroutineScope {
            launch { pendingReads.request() }
            launch { expiredReads.request() }
        }

    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure leaves the prior state.
    private suspend fun readPendingOnce() {
        if (!owns()) return
        val records =
            try {
                readPending()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                return
            }
        if (owns()) pending = currentPendingWelcomes(records, groupIdHex)
    }

    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure leaves the prior state.
    private suspend fun readExpiredOnce() {
        if (!owns()) return
        val roster = rosterIds().mapTo(HashSet(), ::recipientKey)
        val records =
            try {
                readExpired()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                return
            }
        if (owns()) {
            expired = currentExpiredInvites(records, groupIdHex)
            rosterAtExpiredRead = roster
        }
    }

    /**
     * Re-reads pending Welcomes after each event [isChange] accepts, until the stream ends or fails or [owns] stops
     * holding. Each read is launched, so a read held behind MDK's sign-in check never stops events being taken.
     */
    @Suppress("TooGenericExceptionCaught") // A closed subscription is retried by the lifecycle owner.
    suspend fun <T : Any> observe(
        nextEvent: suspend () -> T?,
        isChange: (T) -> Boolean,
    ) = coroutineScope {
        try {
            while (owns()) {
                val event = nextEvent() ?: break
                if (isChange(event)) launch { pendingReads.request() }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            return@coroutineScope
        }
    }

    /**
     * Reads both now and then every [intervalMs] while [owns] holds, each on its own schedule, so a stalled pending
     * read never holds back the expired one. Expired invitations have no MDK event, so this is how they appear.
     */
    suspend fun reconcile(intervalMs: Long) =
        coroutineScope {
            launch { repeatWhileOwned(intervalMs) { pendingReads.request() } }
            launch { repeatWhileOwned(intervalMs) { expiredReads.request() } }
        }

    private suspend fun repeatWhileOwned(
        intervalMs: Long,
        read: suspend () -> Unit,
    ) {
        while (owns()) {
            read()
            delay(intervalMs)
        }
    }

    /**
     * Dismisses every expired record of [inviteeKey] that is listed now, then re-reads. MDK persists the dismissal,
     * so nothing is stored here and the row stays, disabled, until the re-read drops it. A failed call counts as done
     * when the re-read no longer lists its record, which covers a concurrent dismissal on another device.
     */
    suspend fun dismiss(inviteeKey: String): ExpiredInviteDismissal {
        val key = recipientKey(inviteeKey)
        if (!owns() || key in dismissing) return ExpiredInviteDismissal.ABANDONED
        val targets = expired[key]?.custodyIds?.toSet() ?: return ExpiredInviteDismissal.DISMISSED
        dismissing = dismissing + key
        return try {
            dismissAll(key, targets)
        } finally {
            dismissing = dismissing - key
        }
    }

    /** Dismisses every custody id in [targets] while still owned, then re-reads to determine the outcome. */
    @Suppress("TooGenericExceptionCaught") // A failed call is judged by the re-read, not by its error type.
    private suspend fun dismissAll(
        key: String,
        targets: Set<String>,
    ): ExpiredInviteDismissal {
        var abandoned = false
        for (custodyId in targets) {
            if (!owns()) {
                abandoned = true
                break
            }
            try {
                dismissCustody(custodyId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Judged by the re-read below.
            }
        }
        if (abandoned) return ExpiredInviteDismissal.ABANDONED
        refreshExpired()
        val remaining = expired[key]?.custodyIds.orEmpty().filter { it in targets }
        return when {
            !owns() -> ExpiredInviteDismissal.ABANDONED
            remaining.isEmpty() -> ExpiredInviteDismissal.DISMISSED
            else -> ExpiredInviteDismissal.FAILED
        }
    }
}
