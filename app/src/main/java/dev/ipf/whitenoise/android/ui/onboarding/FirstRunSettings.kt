package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.navigation.settingsChain
import dev.ipf.whitenoise.android.ui.navigation.settingsDetailOf
import dev.ipf.whitenoise.android.ui.settings.DiagnosticsScreen
import dev.ipf.whitenoise.android.ui.settings.FirstRunSettingsAccess
import dev.ipf.whitenoise.android.ui.settings.LocalFirstRunSettings
import dev.ipf.whitenoise.android.ui.settings.SettingsHomeViewport
import dev.ipf.whitenoise.android.ui.settings.SettingsScreen

/** Keep the actual openers (including search results) and license id across language changes. */
private val firstRunStackSaver =
    listSaver<List<ShellRoute.Settings>, String>(
        save = { stack -> stack.drop(1).flatMap { listOf(it.detail?.name.orEmpty(), it.arg.orEmpty()) } },
        restore = { saved ->
            settingsChain(null) +
                saved.chunked(2).mapNotNull { (name, arg) ->
                    settingsDetailOf(name)?.let { ShellRoute.Settings(it, arg.ifEmpty { null }) }
                }
        },
    )

/** Reuse Settings and its Back stack without offering actions that require or create an account. */
@Composable
@Suppress("FunctionNaming")
internal fun FirstRunSettings(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val access = FirstRunSettingsAccess(runtimeReady = appState.marmotOrNull() != null)
    var stack by rememberSaveable(stateSaver = firstRunStackSaver) { mutableStateOf(settingsChain(null)) }
    var viewport by rememberSaveable(stateSaver = SettingsHomeViewport.Saver) {
        mutableStateOf(SettingsHomeViewport.Top)
    }
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    CompositionLocalProvider(LocalFirstRunSettings provides access) {
        if (diagnostics && access.runtimeReady) {
            DiagnosticsScreen(appState, onBack = { diagnostics = false })
        } else {
            SettingsScreen(
                appState = appState,
                onBackToChats = onBack,
                onOpenDiagnostics = { diagnostics = true },
                onOpenSupportChat = {},
                stack = stack.takeWhile { access.allows(it.detail) },
                onStackChange = { next -> stack = next.takeWhile { access.allows(it.detail) } },
                homeViewport = viewport,
                onHomeViewportChange = { viewport = it },
            )
        }
    }
}
