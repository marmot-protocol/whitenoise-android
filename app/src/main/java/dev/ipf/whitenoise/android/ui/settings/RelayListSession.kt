package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signedInAccountEligible
import kotlinx.coroutines.flow.first
import java.util.WeakHashMap

/** One relay switch the person set, by what it should become rather than as a whole replacement list. */
internal data class RelayRoleEdit(
    val role: AccountRelayRole,
    val url: String,
    val present: Boolean,
)

/** Remove relay takes the relay out of every list it serves. */
internal fun AccountRelay.removal(): List<RelayRoleEdit> = roles.map { RelayRoleEdit(it, url, present = false) }

/** One waiting [edit] with its own way to publish it, so its result reaches the page that asked for it. */
private class QueuedRelayEdit(
    val edit: RelayRoleEdit,
    val publish: suspend (RelayRoleEdit, AccountRelayListsFfi) -> AccountRelayListsFfi?,
)

/**
 * An attached account, the exact handoff and [generation] it was attached in, and the MarmotKit [runtime] serving it.
 * A wipe of the account in view advances the generation and keeps the runtime. [copy] is the account's copy on this
 * device, which ends only once the account is gone from it. Signing in to the account again starts another copy.
 */
internal data class RelayListOwner(
    val account: String,
    val handoff: Long,
    val generation: Int,
    val runtime: AppMarmotRuntime?,
    val copy: Long,
)

/**
 * The relay lists every Relays page of one attached account shows, kept while pages come and go so a rebuilt page
 * draws at once. It also holds the role changes that are still publishing. All callers run on the main thread.
 */
internal class RelayListSession(
    val owner: RelayListOwner?,
) {
    /** The lists MarmotKit last returned. Edits, health and change attribution start here, never from [projected]. */
    var confirmed by mutableStateOf<AccountRelayListsFfi?>(null)
    var refresh by mutableStateOf(RelayListRefresh.Idle)
    private var queue by mutableStateOf(emptyList<QueuedRelayEdit>())
    private val pending get() = queue.map { it.edit }

    /** True while queued role changes hold the account's operation gate. */
    val editing: Boolean get() = queue.isNotEmpty()

    /** [confirmed] with every waiting change applied in tap order, which is what the pages display. */
    val projected: AccountRelayListsFfi?
        get() =
            confirmed?.let { lists ->
                lists.copy(
                    nip65 = lists.nip65.copy(relays = projectedRelays(lists, RelayListKind.Nip65)),
                    inbox = lists.inbox.copy(relays = projectedRelays(lists, RelayListKind.Inbox)),
                )
            }

    /** The roles of [url] whose wanted state is still publishing. */
    fun pendingRoles(url: String): Set<AccountRelayRole> = pending.filter { it.url == url }.map { it.role }.toSet()

    /** Applies the waiting changes of one [kind] to its confirmed addresses. */
    private fun projectedRelays(
        lists: AccountRelayListsFfi,
        kind: RelayListKind,
    ): List<String> =
        pending.filter { it.role.kind == kind }.fold(lists.relaysFor(kind)) { relays, edit ->
            val others = relays.filterNot { it.trim() == edit.url }
            when {
                !edit.present -> others
                others.size == relays.size -> relays + edit.url
                else -> relays
            }
        }

    /**
     * Publishes [edits] after any already waiting, one at a time under the account's [operations] gate. [publish]
     * receives the lists confirmed by the change before it and returns the current ones, or null when they cannot be
     * read. Dropping a finished change from the queue confirms it or rolls back that switch alone. [mayPublish] is
     * asked before each change, and the first refusal drops everything still waiting. Accepted changes do not depend
     * on this session staying the one on screen.
     *
     * Returns false, changing nothing, before the lists have loaded or while another operation holds the gate.
     */
    fun enqueue(
        edits: List<RelayRoleEdit>,
        operations: RelayOperationState,
        launcher: (suspend () -> Unit) -> Unit,
        mayPublish: suspend () -> Boolean,
        publish: suspend (RelayRoleEdit, AccountRelayListsFfi) -> AccountRelayListsFfi?,
    ): Boolean {
        val draining = editing
        val gateFree = draining || !operations.busy
        if (confirmed == null || !gateFree) return false
        queue = queue + edits.map { QueuedRelayEdit(it, publish) }
        if (draining) return true
        operations.launch(launcher) {
            try {
                while (editing && mayPublish()) {
                    val lists = confirmed ?: break
                    val next = queue.first()
                    next.publish(next.edit, lists)?.let { confirmed = it }
                    queue = queue.drop(1)
                }
            } finally {
                queue = emptyList()
            }
        }
        return true
    }
}

// A settled session holds no AppState reference, so a disposed application state can leave the weak registry.
private val relayListSessions = WeakHashMap<WhiteNoiseAppState, MutableState<RelayListSession>>()

/**
 * The attached account's relay lists. An account switch, sign-out, wipe or runtime change replaces them with an empty
 * session on the next lookup, even when the same account returns, and an open page then follows the replacement. A
 * replaced session may still be publishing. It holds the account's gate until it ends, so the replacement stays empty
 * and accepts no change until it can load the lists those changes produced.
 */
internal fun WhiteNoiseAppState.relayListSession(): RelayListSession {
    val owner = relayListOwner()
    val held =
        synchronized(relayListSessions) {
            relayListSessions.getOrPut(this) { mutableStateOf(RelayListSession(owner)) }
        }
    if (held.value.owner != owner) held.value = RelayListSession(owner)
    return held.value
}

/** Whether [session] still belongs to the attached account, so it may start work and show results. */
internal fun WhiteNoiseAppState.ownsRelayLists(session: RelayListSession): Boolean {
    val current = relayListSession()
    return current === session && current.owner != null
}

/**
 * Whether changes accepted for [owner] may still publish. Switching to another account does not end them, and neither
 * does wiping that one; wiping or removing [owner]'s account and replacing the MarmotKit runtime do. A removed account
 * that is signed in again by now is a new copy, which must not get the old one's changes. Signing out keeps the copy,
 * so changes may publish if the account is signed in again by now, and not while it is signed out. A sign-out or wipe
 * that is still running may be another account's or may fail, so this waits for it to end before looking.
 */
internal suspend fun WhiteNoiseAppState.mayPublishRelayEdits(owner: RelayListOwner?): Boolean {
    while (signOutInProgress || wipeInProgress) snapshotFlow { signOutInProgress || wipeInProgress }.first { !it }
    return canPublishRelayEditsNow(owner)
}

/** Recheck without suspending when teardown might have started while the caller waited for the account lock. */
internal fun WhiteNoiseAppState.canPublishRelayEditsNow(owner: RelayListOwner?): Boolean {
    if (owner == null || captureHostPerformanceRuntimeOwner()?.runtime !== owner.runtime) return false
    return accountSession.copyLifetimes.isCurrent(owner.account, owner.copy) && signedInAccountEligible(owner.account)
}

/** Names the attached account's session, or null while there is none to keep lists for. */
private fun WhiteNoiseAppState.relayListOwner(): RelayListOwner? {
    if (signOutInProgress || wipeInProgress) return null
    val account = activeAccountRef ?: return null
    val runtime = captureHostPerformanceRuntimeOwner()?.runtime
    return accountSession.handoff
        .captureForAccount(account)
        ?.let { RelayListOwner(account, it, runtimeGeneration, runtime, accountSession.copyLifetimes.capture(account)) }
}
