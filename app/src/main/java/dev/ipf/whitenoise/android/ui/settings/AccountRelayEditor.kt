package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.addAccountRelay
import dev.ipf.whitenoise.android.state.addAccountRelays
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
