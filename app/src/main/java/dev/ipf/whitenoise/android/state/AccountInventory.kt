package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The account list [WhiteNoiseAppState] owns, held as Compose state for the UI and published as a [StateFlow] for
 * owners that can run with no Compose runtime. A background-only process never dispatches snapshot apply
 * notifications, so a `snapshotFlow` over these values would miss every write made before an Activity opens.
 */
internal class AccountInventory(
    initialAccounts: List<AccountSummaryFfi>,
    private val onAccountsUpdated: (List<AccountSummaryFfi>) -> Unit = {},
) {
    private var accountsState by mutableStateOf(initialAccounts)
    private var loadedState by mutableStateOf(initialAccounts.isNotEmpty())
    private val published = MutableStateFlow(initialAccounts.takeIf { loadedState })

    /** The last authoritative account list, or null while the list is unread or its latest read failed. */
    val authoritativeAccounts: StateFlow<List<AccountSummaryFfi>?> = published.asStateFlow()

    /** The accounts to show, which may be a retained projection after a failed read. */
    var accounts: List<AccountSummaryFfi>
        get() = accountsState
        set(value) {
            accountsState = value
            publish()
            onAccountsUpdated(value)
        }

    /**
     * Whether the current [accounts] came from a successful account read (or the process's initial accounts), so a
     * missing account can tell "removed" from "not read". Automatic work for an account an authoritative list lacks
     * ends; any other waits (#3308). A failed read clears it, since the list it leaves behind says nothing about
     * which accounts survive, so a surviving account's work is never ended by a refresh that did not complete.
     */
    var loaded: Boolean
        get() = loadedState
        set(value) {
            loadedState = value
            publish()
        }

    /** Republishes after either write, so the flow never pairs a new list with a stale read result. */
    private fun publish() {
        synchronized(published) {
            published.value = if (loadedState) accountsState else null
        }
    }
}
