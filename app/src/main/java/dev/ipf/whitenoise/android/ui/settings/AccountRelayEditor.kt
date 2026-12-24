package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.addAccountRelay
import dev.ipf.whitenoise.android.state.addAccountRelays
import dev.ipf.whitenoise.android.state.canRemoveRelay
import dev.ipf.whitenoise.android.state.loadAccountRelayLists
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
     * receives the notice shown before each change, so the page can pass on a newer one.
     */
    fun queue(
        edits: List<RelayRoleEdit>,
        session: RelayListSession,
        deliverFeedback: (previous: ToastMessage?) -> Unit,
    ): Boolean =
        session.enqueue(
            edits,
            operations,
            launcher = appState::launchMutation,
            isCurrent = { appState.ownsRelayLists(session) },
        ) { edit, confirmed ->
            val previousToast = appState.toast
            val result = setQueued(edit, confirmed)
            deliverFeedback(previousToast)
            result ?: account?.let { appState.loadAccountRelayLists(it) }
        }

    /**
     * Publishes one queued switch against the lists [confirmed] by the change before it. An earlier failure can leave
     * the relay out of the list or make it the last usable one, which the switch could not show when it was tapped.
     */
    suspend fun setQueued(
        edit: RelayRoleEdit,
        confirmed: AccountRelayListsFfi,
    ): AccountRelayListsFfi? {
        val relays = confirmed.relaysFor(edit.role.kind)
        return when {
            edit.present -> set(edit.role.kind, edit.url, present = true)
            // Publishing would remove a read-only entry that the switch never showed as on.
            relays.none { it.trim() == edit.url } -> confirmed
            !canRemoveRelay(relays, edit.url) -> {
                val role = AppText.Resource(edit.role.labelRes)
                appState.present(
                    R.string.toast_relay_update_failed,
                    AppText.Resource(R.string.relay_remove_last_detail, listOf(role)),
                )
                null
            }
            else -> set(edit.role.kind, edit.url, present = false)
        }
    }

    /** Adds the addresses in one write and records it for remote-change detection. */
    suspend fun add(
        kind: RelayListKind,
        urls: List<String>,
        keepExistingInboxRelays: Boolean,
    ): AccountRelayListsFfi? =
        appState.addAccountRelays(
            account,
            kind,
            urls,
            keepExistingInboxRelays,
            operations::recordListEdit,
        )

    /** Restoring defaults publishes and records the address changes for both lists. */
    suspend fun restoreDefaults() = appState.restoreDefaultAccountRelays(account, operations::recordListEdit)
}
