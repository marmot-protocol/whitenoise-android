package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import java.util.WeakHashMap

/** One relay switch the person set, by what it should become rather than as a whole replacement list. */
internal data class RelayRoleEdit(
    val role: AccountRelayRole,
    val url: String,
    val present: Boolean,
)

/** Remove relay takes the relay out of every list it serves. */
internal fun AccountRelay.removal(): List<RelayRoleEdit> = roles.map { RelayRoleEdit(it, url, present = false) }

/** An attached account and the exact handoff and runtime it was attached in. */
internal data class RelayListOwner(
    val account: String,
    val handoff: Long,
    val runtime: Int,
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
    private var pending by mutableStateOf(emptyList<RelayRoleEdit>())

    /** True while queued role changes hold the account's operation gate. */
    val editing: Boolean get() = pending.isNotEmpty()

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
     * read. Dropping a finished change from the queue confirms it or rolls back that switch alone. Work that has not
     * started is dropped once [isCurrent] fails.
     *
     * Returns false, changing nothing, before the lists have loaded or while another operation holds the gate.
     */
    fun enqueue(
        edits: List<RelayRoleEdit>,
        operations: RelayOperationState,
        launcher: (suspend () -> Unit) -> Unit,
        isCurrent: () -> Boolean,
        publish: suspend (RelayRoleEdit, AccountRelayListsFfi) -> AccountRelayListsFfi?,
    ): Boolean {
        val draining = editing
        val gateFree = draining || !operations.busy
        if (confirmed == null || !gateFree || !isCurrent()) return false
        pending = pending + edits
        if (draining) return true
        operations.launch(launcher) {
            try {
                while (editing && isCurrent()) {
                    val lists = confirmed ?: break
                    publish(pending.first(), lists)?.let { confirmed = it }
                    pending = pending.drop(1)
                }
            } finally {
                pending = emptyList()
            }
        }
        return true
    }
}

// A settled session holds no AppState reference, so a disposed application state can leave the weak registry.
private val relayListSessions = WeakHashMap<WhiteNoiseAppState, MutableState<RelayListSession>>()

/**
 * The attached account's relay lists. An account switch, sign-out, wipe or runtime change replaces them with an empty
 * session on the next lookup, even when the same account returns, and an open page then follows the replacement.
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

/** Names the attached account's session, or null while there is none to keep lists for. */
private fun WhiteNoiseAppState.relayListOwner(): RelayListOwner? {
    if (signOutInProgress || wipeInProgress) return null
    val account = activeAccountRef ?: return null
    return accountSession.handoff.captureForAccount(account)?.let { RelayListOwner(account, it, runtimeGeneration) }
}
