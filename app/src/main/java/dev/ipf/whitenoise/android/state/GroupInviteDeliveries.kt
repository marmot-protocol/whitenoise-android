package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.InviteDeliveryFfi
import dev.ipf.marmotkit.InviteDeliveryProblemFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

/** MDK's durable state of one invitation this account sent, reduced to what the Members screen may say. */
internal enum class InviteDeliveryStatus {
    /**
     * MDK's Waiting: it prepared and stored this recipient's Welcome, but the invite commit is not confirmed yet, so
     * nothing sends it. An invite queued before MDK prepares a Welcome has no record at all.
     */
    QUEUED,

    /** Being sent, before any attempt finished or after one that did. */
    SENDING,

    /** Being sent after an attempt that did not reach a relay. */
    DELAYED,

    /** A relay stored the Welcome; never proof that the recipient received it or joined. */
    RELAY_STORED,

    /** No relay stored it by its deadline, and MDK will not send it again. */
    UNDELIVERABLE,

    /** Superseded or withdrawn, so no longer owed. */
    CANCELLED,
}

internal fun InviteDeliveryStateFfi.deliveryStatus(): InviteDeliveryStatus =
    when (this) {
        is InviteDeliveryStateFfi.Waiting -> InviteDeliveryStatus.QUEUED
        is InviteDeliveryStateFfi.Sending ->
            if (lastProblem == null) InviteDeliveryStatus.SENDING else InviteDeliveryStatus.DELAYED
        is InviteDeliveryStateFfi.RelayAccepted -> InviteDeliveryStatus.RELAY_STORED
        is InviteDeliveryStateFfi.Undeliverable -> InviteDeliveryStatus.UNDELIVERABLE
        is InviteDeliveryStateFfi.Cancelled -> InviteDeliveryStatus.CANCELLED
    }

/** Extracts MDK's typed delivery problem for delayed or undeliverable records, or null otherwise. */
internal fun InviteDeliveryStateFfi.deliveryProblem(): InviteDeliveryProblemFfi? =
    when (this) {
        is InviteDeliveryStateFfi.Sending -> lastProblem
        is InviteDeliveryStateFfi.Undeliverable -> cause
        is InviteDeliveryStateFfi.Waiting,
        is InviteDeliveryStateFfi.RelayAccepted,
        is InviteDeliveryStateFfi.Cancelled,
        -> null
    }

/**
 * One invitation record, holding only MDK's typed status and problem category — never relay URLs, device identifiers,
 * or raw errors. The recipient id only joins the record to a roster row and is never displayed.
 */
internal data class InviteDeliveryRecord(
    val groupIdHex: String,
    val recipientHex: String,
    val status: InviteDeliveryStatus,
    val deviceCount: Int = 1,
    val acceptedDeviceCount: Int = 0,
    val problem: InviteDeliveryProblemFfi? = null,
    /** Unix seconds when MDK created the newest device Welcome of this invitation; 0 when it lists none. */
    val createdAt: Long = 0L,
    /** Commit that added this recipient, when MDK recorded one; distinguishes a re-invitation from an older commit. */
    val inviteIdHex: String? = null,
)

/** Projects MDK's FFI delivery record into UI-safe status, device counts, typed problem, commit and Welcome time. */
internal fun InviteDeliveryFfi.toRecord(): InviteDeliveryRecord =
    InviteDeliveryRecord(
        groupIdHex = groupIdHex,
        recipientHex = recipientHex,
        status = state.deliveryStatus(),
        deviceCount = deviceCount.toInt(),
        acceptedDeviceCount = acceptedDeviceCount.toInt(),
        problem = state.deliveryProblem(),
        createdAt = devices.maxOfOrNull { it.createdAt.toLong() } ?: 0L,
        inviteIdHex = inviteIdHex,
    )

/** What a Members row adds about an invitation; an invitation with nothing to add has no note. */
internal sealed interface InviteDeliveryNote {
    data object Queued : InviteDeliveryNote

    data object Sending : InviteDeliveryNote

    /** Delivery hit [problem] on the last attempt, and MDK will keep retrying. */
    data class Delayed(
        val problem: InviteDeliveryProblemFfi? = null,
    ) : InviteDeliveryNote

    /** Delivery ended before its deadline with [cause], and MDK will not send it again. */
    data class Undeliverable(
        val cause: InviteDeliveryProblemFfi? = null,
    ) : InviteDeliveryNote

    /** A relay stored the Welcome for [stored] of the recipient's [devices] devices. */
    data class PartlyStored(
        val stored: Int,
        val devices: Int,
    ) : InviteDeliveryNote
}

/**
 * Returns the accurate clipboard instruction resource for [InviteDeliveryNote], or null when no inbox-relay guidance
 * accurately matches the cause and delivery state. Terminal states never ask the inviter to retry because Add members
 * excludes people already on the roster and MDK will not resend an Undeliverable Welcome.
 */
@StringRes
internal fun InviteDeliveryNote.inboxRelayInstructionsRes(): Int? =
    when (this) {
        is InviteDeliveryNote.Delayed ->
            R.string.group_invite_inbox_instructions_no_inbox_retrying.takeIf {
                problem == InviteDeliveryProblemFfi.NO_INBOX_RELAYS
            }
        is InviteDeliveryNote.Undeliverable ->
            when (cause) {
                InviteDeliveryProblemFfi.NO_INBOX_RELAYS -> R.string.group_invite_inbox_instructions_no_inbox_terminal
                InviteDeliveryProblemFfi.REFUSED_BY_RELAYS -> R.string.group_invite_inbox_instructions_refused_terminal
                InviteDeliveryProblemFfi.RELAYS_UNREACHABLE,
                InviteDeliveryProblemFfi.MIXED,
                InviteDeliveryProblemFfi.TOO_LARGE,
                InviteDeliveryProblemFfi.KEY_PACKAGE_RETIRED,
                InviteDeliveryProblemFfi.INBOX_LOOKUP_FAILED,
                InviteDeliveryProblemFfi.PROOF_OF_WORK_REQUIRED,
                null,
                -> null
            }
        InviteDeliveryNote.Queued,
        InviteDeliveryNote.Sending,
        is InviteDeliveryNote.PartlyStored,
        -> null
    }

/** Whether the inviter has an accurate inbox-relay instruction message to copy for this delivery state. */
internal val InviteDeliveryNote.offersInboxRelayInstructions: Boolean
    get() = inboxRelayInstructionsRes() != null

/** A relay storing every device's Welcome, or a cancelled invitation, needs no note beside the roster. */
internal fun InviteDeliveryRecord.note(): InviteDeliveryNote? =
    when (status) {
        InviteDeliveryStatus.QUEUED -> InviteDeliveryNote.Queued
        InviteDeliveryStatus.SENDING -> InviteDeliveryNote.Sending
        InviteDeliveryStatus.DELAYED -> InviteDeliveryNote.Delayed(problem)
        InviteDeliveryStatus.UNDELIVERABLE -> InviteDeliveryNote.Undeliverable(problem)
        InviteDeliveryStatus.RELAY_STORED ->
            InviteDeliveryNote
                .PartlyStored(acceptedDeviceCount, deviceCount)
                .takeIf { acceptedDeviceCount in 1 until deviceCount }
        InviteDeliveryStatus.CANCELLED -> null
    }

/** Case- and whitespace-insensitive key joining MDK invitation records to roster rows. */
internal fun recipientKey(hex: String): String = hex.trim().lowercase(Locale.ROOT)

/**
 * Each recipient's current invitation in [groupIdHex], keyed case-insensitively. MDK keeps one latest record per
 * group and recipient, so nothing here orders or merges records. A cancelled record leaves its recipient without one.
 */
internal fun currentInviteDeliveries(
    records: List<InviteDeliveryRecord>,
    groupIdHex: String,
): Map<String, InviteDeliveryRecord> =
    records
        .filter { it.groupIdHex.equals(groupIdHex, ignoreCase = true) && it.status != InviteDeliveryStatus.CANCELLED }
        .associateBy { recipientKey(it.recipientHex) }

/**
 * The note beside a rostered member. The roster stays authoritative: a note never makes someone a member, and a
 * pending roster change for [memberIdHex] wins over an older invitation's state.
 */
internal fun inviteDeliveryNote(
    deliveries: Map<String, InviteDeliveryRecord>,
    memberIdHex: String,
    mutationPending: Boolean,
): InviteDeliveryNote? = if (mutationPending) null else deliveries[recipientKey(memberIdHex)]?.note()

/**
 * Invitees with a Waiting record but no row yet: neither in [rosterIds] nor in a pending invitation. Any other state of
 * someone off the roster is an invitation the roster has since moved past, so it is not shown. [rosterIds] must be the
 * authoritative roster, never one that hides a member optimistically while their removal is pending.
 */
internal fun queuedInviteesWithoutRow(
    deliveries: Map<String, InviteDeliveryRecord>,
    rosterIds: Collection<String>,
    pendingInviteRefs: Collection<String>,
): List<String> {
    val shown = (rosterIds + pendingInviteRefs).mapTo(HashSet(), ::recipientKey)
    return deliveries.values
        .filter { it.status == InviteDeliveryStatus.QUEUED && recipientKey(it.recipientHex) !in shown }
        .map { it.recipientHex }
}

/**
 * Mirrors MDK's invitation records for one group of one account. MDK owns them durably: each refresh re-reads
 * [readDeliveries], and change events are only a trigger to do so, backed by [reconcile]. Reads are serialized so an
 * older read never replaces a newer one, and nothing is published once [owns] says the account or runtime has moved on.
 * [rosterIds] is the authoritative roster each read starts from, published with it as [rosterAtRead].
 */
@Stable
internal class GroupInviteDeliveries(
    val accountRef: String,
    val groupIdHex: String,
    private val readDeliveries: suspend () -> List<InviteDeliveryRecord>,
    private val rosterIds: () -> Collection<String> = { emptyList() },
    val owns: () -> Boolean,
) {
    var deliveries by mutableStateOf<Map<String, InviteDeliveryRecord>>(emptyMap())
        private set

    /**
     * The roster when [deliveries] was read. Someone on it then but off the roster now left after that read, so their
     * record predates the change and gets no queued row until the read the roster change triggers replaces it.
     */
    var rosterAtRead by mutableStateOf<Set<String>>(emptySet())
        private set

    private val reads = Mutex()

    /** Re-reads the records; a failed advisory read keeps what is shown. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure leaves the prior state.
    suspend fun refresh() {
        reads.withLock {
            if (!owns()) return
            val roster = rosterIds().toSet()
            val records =
                try {
                    readDeliveries()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    return
                }
            if (owns()) {
                deliveries = currentInviteDeliveries(records, groupIdHex)
                rosterAtRead = roster
            }
        }
    }

    /**
     * Reads once, then re-reads after each event [isChange] accepts, until the stream ends or fails or [owns] stops
     * holding, so a holder that lost its account or runtime takes no further event from the stream.
     */
    @Suppress("TooGenericExceptionCaught") // A closed subscription is retried by the lifecycle owner.
    suspend fun <T : Any> observe(
        nextEvent: suspend () -> T?,
        isChange: (T) -> Boolean,
    ) {
        refresh()
        try {
            while (owns()) {
                val event = nextEvent() ?: return
                if (isChange(event)) refresh()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            return
        }
    }

    /**
     * Re-reads every [intervalMs] while [owns] holds, so a dropped or lagged change event, or a failed read that no
     * later event retries, cannot leave a status stale. It only reads MDK's local records; it never sends anything.
     */
    suspend fun reconcile(intervalMs: Long) {
        while (owns()) {
            delay(intervalMs)
            refresh()
        }
    }
}
