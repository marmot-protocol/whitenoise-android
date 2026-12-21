package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ExternalTreeInviteAcceptOutcomeFfi
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The user's answer to an invite whose group data sits on a host outside the usual servers. */
internal enum class ExternalTreeInviteAction { LOAD, DECLINE }

/**
 * Presents one account's invites whose group data (the ratchet tree) is hosted only outside the deployment's
 * media servers. MDK holds each one until the user agrees to contact that host; this holder mirrors the latest
 * read for the chat list and passes the user's load or decline back. One action runs at a time, and every
 * action ends with a fresh read because MDK alone decides whether the invite is still pending.
 */
@Stable
internal class PendingExternalTreeInvites(
    private val accountRef: String,
    private val readInvites: suspend (accountRef: String) -> List<PendingExternalTreeInviteFfi>,
    private val acceptInvite: suspend (accountRef: String, deliveryIdHex: String) -> ExternalTreeInviteAcceptOutcomeFfi,
    private val declineInvite: suspend (accountRef: String, deliveryIdHex: String) -> Boolean,
    private val accountSelection: () -> Long,
    private val ownsAccount: () -> Boolean = { true },
    private val reportFailure: (ExternalTreeInviteAction, Throwable) -> Unit = { _, _ -> },
) {
    var invites by mutableStateOf<List<PendingExternalTreeInviteFfi>>(emptyList())
        private set

    /** The chat list has room for one card, so show the earliest received invite first. */
    val oldestInvite: PendingExternalTreeInviteFfi?
        get() = invites.minWithOrNull(compareBy({ it.receivedAt }, { it.deliveryIdHex }))

    /** The delivery whose load or decline is running; every invite's actions wait until it settles. */
    var busyDeliveryId by mutableStateOf<String?>(null)
        private set

    // Serializes read-and-publish so an older read can never replace a newer one.
    private val reads = Mutex()
    private val actions = Mutex()
    private var active = true

    /** Retires this screen owner so late reads and taps cannot outlive its account or runtime. */
    fun close() {
        active = false
        invites = emptyList()
    }

    /** Rejects a result if its account selection changed, including switching away and back. */
    private fun isCurrent(selection: Long): Boolean = active && ownsAccount() && accountSelection() == selection

    /** Re-reads the account's pending invites; a failed read keeps what is shown. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure leaves the prior list.
    suspend fun refresh() {
        reads.withLock {
            currentCoroutineContext().ensureActive()
            val selection = accountSelection()
            if (!isCurrent(selection)) return
            val current =
                try {
                    readInvites(accountRef)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    return
                }
            currentCoroutineContext().ensureActive()
            if (isCurrent(selection)) invites = current
        }
    }

    /** Reads once, then re-reads whenever the runtime reports this account's pending invites changed. */
    @Suppress("TooGenericExceptionCaught") // A closed subscription is retried by the lifecycle owner.
    suspend fun observe(nextEvent: suspend () -> MarmotEventFfi?) {
        refresh()
        try {
            while (active && ownsAccount()) {
                currentCoroutineContext().ensureActive()
                val event = nextEvent() ?: return
                if (isPendingExternalTreeInvitesChange(event, accountRef)) refresh()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            return
        }
    }

    /** Agrees to contact the invite's external host so MDK can fetch the group data and add the invite. */
    suspend fun load(deliveryIdHex: String) {
        run(ExternalTreeInviteAction.LOAD, deliveryIdHex) { acceptInvite(accountRef, it) }
    }

    /** Rejects the invite without contacting its host. A false result means it was already gone. */
    suspend fun decline(deliveryIdHex: String) {
        run(ExternalTreeInviteAction.DECLINE, deliveryIdHex) { declineInvite(accountRef, it) }
    }

    /** Claims the single action slot and associates a failure with the initiating account selection. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure is reported to the user.
    private suspend fun run(
        action: ExternalTreeInviteAction,
        deliveryIdHex: String,
        call: suspend (String) -> Any,
    ) {
        currentCoroutineContext().ensureActive()
        if (!actions.tryLock()) return
        try {
            val selection = accountSelection()
            if (!isCurrent(selection) || invites.none { it.deliveryIdHex == deliveryIdHex }) return
            busyDeliveryId = deliveryIdHex
            val failure =
                try {
                    call(deliveryIdHex)
                    null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Throwable) {
                    failure
                }
            currentCoroutineContext().ensureActive()
            if (isCurrent(selection)) {
                refresh()
                if (failure != null && isCurrent(selection)) reportFailure(action, failure)
            }
        } finally {
            busyDeliveryId = null
            actions.unlock()
        }
    }
}

/** True for the runtime's signal that [accountRef]'s consent-pending invites may have changed. */
internal fun isPendingExternalTreeInvitesChange(
    event: MarmotEventFfi,
    accountRef: String?,
): Boolean = event is MarmotEventFfi.PendingExternalTreeInvitesChanged && event.accountLabel == accountRef

/**
 * Names every host loading would contact, showing the Unicode form beside its ASCII form when they differ so a
 * look-alike internationalized name cannot pass as a familiar one.
 */
internal fun externalTreeInviteHostLabel(hosts: List<ExternalTreeInviteHostFfi>): String =
    hosts.joinToString(", ") { host ->
        if (host.unicode.isBlank() || host.unicode == host.ascii) host.ascii else "${host.unicode} (${host.ascii})"
    }
