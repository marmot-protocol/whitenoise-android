package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** The user's answer to an invite whose group data sits on a host outside the usual servers. */
internal enum class ExternalTreeInviteAction { LOAD, DECLINE }

/**
 * Presents one account's invites whose group data (the ratchet tree) is hosted only outside the deployment's
 * media servers. MDK holds each one until the user agrees to contact that host; this holder mirrors the latest
 * read for the chat list and passes the user's load or decline back. One action runs at a time, and every
 * successful action removes its resolved delivery before reconciling the remaining invites with MDK.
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

    /** Retires this account/runtime owner so late reads and taps cannot outlive its account or runtime. */
    fun close() {
        active = false
        invites = emptyList()
    }

    /** Rejects a result if its account selection changed, including switching away and back. */
    private fun isCurrent(selection: Long): Boolean = active && ownsAccount() && accountSelection() == selection

    /** Re-reads the account's pending invites; a failed read keeps what is shown. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure leaves the prior list.
    suspend fun refresh(expectedSelection: Long = accountSelection()) {
        reads.withLock {
            currentCoroutineContext().ensureActive()
            if (!isCurrent(expectedSelection)) return
            val current =
                try {
                    readInvites(accountRef)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    null
                }
            currentCoroutineContext().ensureActive()
            if (current != null && isCurrent(expectedSelection)) invites = current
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
            if (failure == null) {
                reads.withLock { invites = invites.filterNot { it.deliveryIdHex == deliveryIdHex } }
            }
            if (isCurrent(selection)) {
                refresh(selection)
                if (failure != null && failure !is StaleExternalTreeInviteOwnerException && isCurrent(selection)) {
                    reportFailure(action, failure)
                }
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
    hosts
        .mapNotNull { host ->
            val ascii = host.ascii.takeIf { it.isNotBlank() }
            val unicode = host.unicode.takeIf { it.isNotBlank() }
            when {
                unicode == null -> ascii?.let { "\u2066$it\u2069" }
                ascii == null || unicode == ascii -> "\u2066$unicode\u2069"
                else -> "\u2066$unicode\u2069 (\u2066$ascii\u2069)"
            }
        }.joinToString(", ")

/** A handoff mismatch skips this read without cancelling the event observer. */
private class StaleExternalTreeInviteOwnerException : Exception("External invite owner changed")

/** Rejects stale native dispatch with a non-cancellation signal understood by the holder. */
internal fun requireExternalTreeInviteOwner(current: Boolean) {
    if (!current) throw StaleExternalTreeInviteOwnerException()
}

/**
 * Shares holders across Chats visits while a screen or app mutation retains them. Weak values avoid retaining
 * an app state through the holder's callbacks; an in-flight mutation keeps its single-flight owner alive.
 * Access is confined to the main thread, like the app's mutation launcher and Compose state.
 */
internal class PendingExternalTreeInviteOwners {
    private val holders = mutableMapOf<Pair<String, Int>, Entry>()

    /** Returns the same action lock and busy state for this account/runtime, including after navigation. */
    fun get(
        accountRef: String,
        runtimeGeneration: Int,
        runtime: Any,
        create: () -> PendingExternalTreeInvites,
    ): PendingExternalTreeInvites {
        holders.entries.removeAll { it.value.holder.get() == null }
        val key = accountRef to runtimeGeneration
        val entry = holders[key]?.takeIf { it.runtime.get() === runtime }
        return entry?.holder?.get() ?: create().also { holders[key] = Entry(WeakReference(runtime), WeakReference(it)) }
    }

    private data class Entry(
        val runtime: WeakReference<Any>,
        val holder: WeakReference<PendingExternalTreeInvites>,
    )
}

private val externalTreeInviteOwners = WeakHashMap<WhiteNoiseAppState, PendingExternalTreeInviteOwners>()

/** Keeps the holder registry outside screen composition without adding protocol state to the app state. */
internal fun WhiteNoiseAppState.externalTreeInviteOwners(): PendingExternalTreeInviteOwners =
    externalTreeInviteOwners.getOrPut(this) { PendingExternalTreeInviteOwners() }

// Runtime publication also occurs on IO; the signal does not retain either the runtime or its app owner.
private val externalTreeInviteRuntimeSignals = WeakHashMap<WhiteNoiseAppState, MutableIntState>()

/** Observes initial runtime attach as well as replacement; runtimeGeneration only covers destructive recovery. */
internal fun WhiteNoiseAppState.externalTreeInviteRuntimeSignal(): State<Int> =
    synchronized(externalTreeInviteRuntimeSignals) {
        externalTreeInviteRuntimeSignals.getOrPut(this) { mutableIntStateOf(0) }
    }

/** Publishes the runtime field before waking compositions that previously saw no runtime. */
internal fun WhiteNoiseAppState.publishExternalTreeInviteRuntime(publish: () -> Unit) {
    synchronized(externalTreeInviteRuntimeSignals) {
        publish()
        externalTreeInviteRuntimeSignals.getOrPut(this) { mutableIntStateOf(0) }.intValue++
    }
}
