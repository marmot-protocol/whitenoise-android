package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.addAccountRelay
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
    ): AccountRelayListsFfi? {
        val lists =
            if (present) {
                appState.addAccountRelay(account, kind, url)
            } else {
                appState.removeAccountRelay(account, kind, url)
            }
        return lists?.also { operations.recordListEdit(kind) }
    }

    /** Restoring defaults publishes both lists and advances both local edit generations. */
    suspend fun restoreDefaults(): AccountRelayListsFfi? =
        appState.restoreDefaultAccountRelays(account)?.also {
            RelayListKind.entries.forEach(operations::recordListEdit)
        }
}
