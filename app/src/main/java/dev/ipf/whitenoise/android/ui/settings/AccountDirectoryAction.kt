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

        /** Always read back the account's effective preference, including after a change. */
        suspend fun update(change: Boolean? = null) {
            restricted = null
            failed = false
            val read =
                runCatchingCancellable {
                    app.withCurrentAccountLifetime {
                        check(app.activeAccountRef == account && app.runtimeGeneration == epoch)
                        app.marmotIo {
                            if (change != null) setAccountSelectedRelaysOnly(account, change)
                            accountSelectedRelaysOnly(account)
                        }
                    }
                }
            restricted = read.getOrNull()
            failed = read.isFailure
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
                        check(app.activeAccountRef == account && app.runtimeGeneration == epoch)
                        app.marmotIo {
                            directoryPreview(account, accountRelays(accountRelayLists(account)).map { it.url })
                        }
                    }
                },
                onSave = {
                    scope.launch { update(it) }
                    true
                },
            )
        }
    }
}
