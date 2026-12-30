package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.UnseenRelayListRead
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.addAccountRelay
import dev.ipf.whitenoise.android.state.addAccountRelays
import dev.ipf.whitenoise.android.state.canRemoveRelay
import dev.ipf.whitenoise.android.state.loadAccountRelayLists
import dev.ipf.whitenoise.android.state.readUnseenRelayLists
import dev.ipf.whitenoise.android.state.removeAccountRelay
import dev.ipf.whitenoise.android.state.restoreDefaultAccountRelays

/** Records successful Settings writes so Chats can distinguish local edits from observed changes. */
internal class AccountRelayEditor(
    private val appState: WhiteNoiseAppState,
    private val account: String?,
    private val operations: RelayOperationState,
) {
    /** Adds or removes one role and records the edit only after publication succeeds. */
    suspend fun set(
        kind: RelayListKind,
        url: String,
        present: Boolean,
    ): AccountRelayListsFfi? =
        if (present) {
            appState.addAccountRelay(account, kind, url, operations::recordListEdit)
        } else {
            appState.removeAccountRelay(account, kind, url, operations::recordListEdit)
        }

    /**
     * Queues role changes behind any still publishing and reports whether they were accepted. [deliverFeedback]
     * receives the notice shown before each of these [edits], so the page that asked can pass on a newer one. Accepted
     * changes keep publishing after an account switch, without showing anything on the account that replaced this one.
     */
    fun queue(
        edits: List<RelayRoleEdit>,
        session: RelayListSession,
        deliverFeedback: (previous: ToastMessage?) -> Unit,
    ): Boolean =
        appState.ownsRelayLists(session) &&
            session.enqueue(
                edits,
                operations,
                launcher = appState::launchMutation,
                mayPublish = { appState.mayPublishRelayEdits(session.owner) },
            ) { edit, confirmed ->
                val previousToast = appState.toast
                val result = setQueued(edit, confirmed, session)
                deliverFeedback(previousToast)
                result ?: account?.let { appState.loadAccountRelayLists(it) }
            }

    /**
     * Publishes one queued switch against the lists [confirmed] by the change before it. An earlier failure can leave
     * the relay out of the list or make it the last usable one, which the switch could not show when it was tapped.
     * The refusal is shown only while [session] is still the one on screen.
     */
    suspend fun setQueued(
        edit: RelayRoleEdit,
        confirmed: AccountRelayListsFfi,
        session: RelayListSession,
    ): AccountRelayListsFfi? {
        val relays = confirmed.relaysFor(edit.role.kind)
        return when {
            edit.present -> set(edit.role.kind, edit.url, present = true)
            // Publishing would remove a read-only entry that the switch never showed as on.
            relays.none { it.trim() == edit.url } -> confirmed
            !canRemoveRelay(relays, edit.url) -> {
                if (appState.ownsRelayLists(session)) {
                    val role = AppText.Resource(edit.role.labelRes)
                    appState.present(
                        R.string.toast_relay_update_failed,
                        AppText.Resource(R.string.relay_remove_last_detail, listOf(role)),
                    )
                }
                null
            }
            else -> set(edit.role.kind, edit.url, present = false)
        }
    }

    /**
     * Adds [urls] to each of [roles] that [existing] does not list them under, in one write per list. Before writing
     * anything, reads the published lists that this device has not seen. A failed read writes nothing, and so does a
     * read that finds no list of a kind outside [newLists], the new lists the person has confirmed (#3818).
     */
    suspend fun addRoles(
        existing: List<AccountRelay>,
        urls: List<String>,
        roles: Set<AccountRelayRole>,
        keepExistingInboxRelays: Boolean,
        newLists: Set<RelayListKind>,
    ): RelayAdditionResult {
        val additions =
            roles
                .associateWith { role -> urls.filter { role in missingRelayRoles(existing, it, roles) } }
                .filterValues { it.isNotEmpty() }
        val unseen = additions.keys.mapTo(mutableSetOf()) { it.kind } - newLists
        return when (val read = account?.let { appState.readUnseenRelayLists(it, unseen) }) {
            UnseenRelayListRead.Failed -> RelayAdditionResult.Failed(null)
            is UnseenRelayListRead.NotFound -> RelayAdditionResult.NewListsNotFound(read.kinds + newLists)
            else -> write(additions, keepExistingInboxRelays, newLists)
        }
    }

    /** Writes each list's [additions] and records them for remote-change detection, trying every list. */
    private suspend fun write(
        additions: Map<AccountRelayRole, List<String>>,
        keepExistingInboxRelays: Boolean,
        newLists: Set<RelayListKind>,
    ): RelayAdditionResult {
        var updated: AccountRelayListsFfi? = null
        var allAdded = true
        additions.forEach { (role, urls) ->
            val result =
                appState.addAccountRelays(
                    account,
                    role.kind,
                    urls,
                    keepExistingInboxRelays,
                    newListConfirmed = role.kind in newLists,
                    onPublished = operations::recordListEdit,
                )
            if (result == null) allAdded = false else updated = result
        }
        return if (allAdded) RelayAdditionResult.Added(updated) else RelayAdditionResult.Failed(updated)
    }

    /** Restoring defaults publishes and records the address changes for both lists. */
    suspend fun restoreDefaults() = appState.restoreDefaultAccountRelays(account, operations::recordListEdit)
}

/** How one Add relay submission ended, with the lists after its last write, or null when nothing was written. */
internal sealed interface RelayAdditionResult {
    val lists: AccountRelayListsFfi?

    /** Every selected role now holds the addresses. */
    data class Added(
        override val lists: AccountRelayListsFfi?,
    ) : RelayAdditionResult

    /** A read or a write failed. Any write before it went through. */
    data class Failed(
        override val lists: AccountRelayListsFfi?,
    ) : RelayAdditionResult

    /** Nothing was written: no published list of these [kinds] was found, so the person must confirm new ones. */
    data class NewListsNotFound(
        val kinds: Set<RelayListKind>,
    ) : RelayAdditionResult {
        override val lists: AccountRelayListsFfi? get() = null
    }
}
