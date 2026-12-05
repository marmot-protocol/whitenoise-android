@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.launch

/**
 * Keeps the active account's per-group sync facts current while the app is visible: reads MDK's recovery status
 * and advances the clock that expires time-bounded states. Events are taken by the process-wide event loop, so
 * nothing sent while the app was hidden is lost. Reads wait for bootstrap to reach [AppPhase.Ready], see
 * [groupSyncReadAccount].
 */
@Composable
internal fun GroupSyncStatusHost(appState: WhiteNoiseAppState) {
    val accountRef = groupSyncReadAccount(appState.phase, appState.activeAccountRef)
    val generation = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val owner = appState.runtimeMirrors.groupSync
    LaunchedEffect(owner, accountRef, generation, lifecycle) {
        val account = accountRef ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { owner.runClock() }
            owner.runReads(account) { appState.marmotIo { accountRecoveryStatus(account) } }
        }
    }
}

/**
 * The account whose recovery status may be read, or null before bootstrap is [AppPhase.Ready]. A cold start
 * restores [accountRef] from preferences, and the read starts that account's MDK worker. Before `Marmot.start()`
 * the worker's store open and hydration contend with the per-account reads of privacy configuration (#4317), and
 * sync facts mean nothing until the runtime runs, so the first read waits for local activation.
 */
internal fun groupSyncReadAccount(
    phase: AppPhase,
    accountRef: String?,
): String? = accountRef.takeIf { phase == AppPhase.Ready }
