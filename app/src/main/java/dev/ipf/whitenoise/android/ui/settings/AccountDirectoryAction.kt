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
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.signedInAccountEligible
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryAction
import dev.ipf.whitenoise.android.ui.onboarding.setup.directoryPreview
import kotlinx.coroutines.launch

/** Keep the choice reachable after setup finishes, including accounts created without an interactive checkpoint. */
@Composable
@Suppress("FunctionNaming")
internal fun AccountDirectoryAction(
    app: WhiteNoiseAppState,
    account: String,
    enabled: Boolean,
) {
    val epoch = app.runtimeGeneration
    key(app, account, epoch) {
        val scope = rememberCoroutineScope()
        var restricted by remember { mutableStateOf<Boolean?>(null) }
        var failed by remember { mutableStateOf(false) }

        val preference = remember { DirectoryPreference(app, account, epoch) }

        /** Read back the effective choice after a save, or offer Retry if the read failed. */
        suspend fun update(change: Boolean? = null) {
            restricted = null
            failed = false
            restricted = preference.read(change)
            failed = restricted == null
        }

        LaunchedEffect(Unit) { update() }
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
                    val accepted = preference.isCurrent()
                    if (accepted) app.launchMutation { update(it) }
                    accepted
                },
            )
        }
    }
}

/** An accepted save follows the original signed-in account across navigation and account switches. */
private class DirectoryPreference(
    private val app: WhiteNoiseAppState,
    private val account: String,
    private val epoch: Int,
) {
    private val copies = app.accountSession.copyLifetimes
    private val copy = copies.capture(account)

    /** Never apply an old choice to a replaced runtime or a new local copy of the same account. */
    private fun eligible() =
        app.runtimeGeneration == epoch &&
            copies.isCurrent(account, copy) &&
            app.signedInAccountEligible(account)

    /** Only the active owner can start a change or receive its feedback. */
    fun isCurrent() = app.activeAccountRef == account && eligible()

    /** Serialize the optional write and readback. A failed read alone must not report a failed save. */
    suspend fun read(change: Boolean?): Boolean? {
        var writePending = change != null
        val result =
            runCatchingCancellable {
                app.withAccountLifetime {
                    if (!eligible() || (change == null && app.activeAccountRef != account)) {
                        return@withAccountLifetime null
                    }
                    app.marmotIo {
                        if (change != null) {
                            setAccountSelectedRelaysOnly(account, change)
                            writePending = false
                        }
                        accountSelectedRelaysOnly(account)
                    }
                }
            }
        if (writePending && result.isFailure && isCurrent()) {
            app.present(R.string.toast_relay_update_failed)
        }
        return result.getOrNull()
    }
}
