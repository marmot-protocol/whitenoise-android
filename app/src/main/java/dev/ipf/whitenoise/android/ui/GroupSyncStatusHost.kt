@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.launch

/**
 * Keeps the active account's per-group sync facts current while the app is visible: reads MDK's recovery status
 * and advances the clock that expires time-bounded states. Events are taken by the process-wide event loop, so
 * nothing sent while the app was hidden is lost.
 */
@Composable
internal fun GroupSyncStatusHost(appState: WhiteNoiseAppState) {
    val accountRef = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val owner = appState.groupSyncStatus
    LaunchedEffect(owner, accountRef, generation, lifecycle) {
        val account = accountRef ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { owner.runClock() }
            owner.runReads(account, generation) { appState.marmotIo { accountRecoveryStatus(account) } }
        }
    }
}
