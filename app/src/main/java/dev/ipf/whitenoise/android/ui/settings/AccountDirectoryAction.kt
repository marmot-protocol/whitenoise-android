package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryAction
import dev.ipf.whitenoise.android.ui.onboarding.setup.directoryPreview
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Keep the choice reachable after setup finishes, including accounts created without an interactive checkpoint. */
@Composable
@Suppress("FunctionNaming")
internal fun AccountDirectoryAction(
    app: WhiteNoiseAppState,
    account: String,
    enabled: Boolean,
) {
    val session = app.relayListSession()
    val owner = session.owner?.takeIf { it.account == account } ?: return
    key(app, session) {
        val scope = rememberCoroutineScope()
        var restricted by remember { mutableStateOf<Boolean?>(null) }
        var failed by remember { mutableStateOf(false) }

        val operations = remember { app.relayOperationState(account) }
        val preference = remember { DirectoryPreference(app, owner) }

        /** Read back the effective choice after a save, or offer Retry if the read failed. */
        suspend fun update(change: Boolean? = null) {
            restricted = null
            failed = false
            restricted = preference.read(change)
            failed = restricted == null
        }

        LaunchedEffect(Unit) {
            // A reopened screen must not read the old value ahead of an accepted save.
            snapshotFlow { operations.busy }.first { !it }
            update()
        }
        if (failed) {
            TextButton(onClick = { scope.launch { update() } }, enabled = enabled) {
                Text(stringResource(R.string.setup_directory_retry))
            }
        }
        restricted?.let { saved ->
            DirectoryAction(
                restricted = saved,
                enabled = enabled,
                load = {
                    app.withCurrentAccountLifetime {
                        check(preference.isCurrent())
                        app.marmotIo {
                            directoryPreview(account, accountRelays(accountRelayLists(account)).map { it.url })
                        }
                    }
                },
                onSave = {
                    // An accepted write must survive leaving Settings while it waits for the account lock.
                    val accepted = !operations.busy && app.ownsRelayLists(session) && preference.isCurrent()
                    if (accepted) operations.launch(launcher = app::launchMutation) { update(it) }
                    accepted
                },
            )
        }
    }
}

/** An accepted save follows the original signed-in account across navigation and account switches. */
private class DirectoryPreference(
    private val app: WhiteNoiseAppState,
    private val owner: RelayListOwner,
) {
    /** Only the active owner can start a change or receive its feedback. */
    fun isCurrent() = app.activeAccountRef == owner.account && app.canPublishRelayEditsNow(owner)

    /** Reads stay screen-scoped. An accepted write follows the original account, even after a switch. */
    suspend fun read(change: Boolean?): Boolean? {
        if (change != null) return save(change)
        return runCatchingCancellable {
            app.withCurrentAccountLifetime {
                check(isCurrent())
                app.marmotIo { accountSelectedRelaysOnly(owner.account) }
            }
        }.getOrNull()
    }

    /** Wait outside the lock. A teardown queued behind us needs that same lock to finish. */
    private suspend fun save(change: Boolean): Boolean? {
        while (app.mayPublishRelayEdits(owner)) {
            val result =
                app.withAccountLifetime {
                    // A teardown can start between the outer check and lock acquisition.
                    if (!app.canPublishRelayEditsNow(owner)) return@withAccountLifetime null
                    writeAndReadBack(change)
                }
            // Retry only the eligibility check. Never replay a failed write or readback.
            if (result != null) return result.getOrNull()
        }
        return null
    }

    /** Keep a native failure distinct from a deferred write, and report only a failed setter. */
    private suspend fun writeAndReadBack(change: Boolean): Result<Boolean> {
        var writePending = true
        val result =
            runCatchingCancellable {
                app.marmotIo {
                    setAccountSelectedRelaysOnly(owner.account, change)
                    writePending = false
                    accountSelectedRelaysOnly(owner.account)
                }
            }
        if (writePending && result.isFailure && isCurrent()) {
            app.present(R.string.toast_relay_update_failed)
        }
        return result
    }
}
