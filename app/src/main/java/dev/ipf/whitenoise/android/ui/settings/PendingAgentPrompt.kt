package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.keepsPendingPrompt
import dev.ipf.whitenoise.android.ui.findActivity

/**
 * Finishes the Copy or Share tap that created the account, once its [prompt] exists. The tap belongs to this visit:
 * leaving the page calls [onLeave], while a recreated activity shows the same visit again and keeps it.
 */
@Composable
internal fun PendingAgentPromptEffect(
    prompt: String?,
    takePending: () -> AgentPromptAction?,
    onLeave: () -> Unit,
    onAction: (AgentPromptAction) -> Unit,
) {
    val activity = LocalContext.current.findActivity()
    val leave = rememberUpdatedState(onLeave)
    DisposableEffect(activity) {
        onDispose { if (activity?.isChangingConfigurations != true) leave.value() }
    }
    LaunchedEffect(prompt) {
        if (prompt != null) takePending()?.let(onAction)
    }
}

/** Drops a waiting Copy or Share when the app locks, signs out or shows another account, whichever page is open. */
@Composable
internal fun PendingAgentPromptGuard(appState: WhiteNoiseAppState) {
    val keeps = appState.keepsPendingPrompt()
    LaunchedEffect(keeps) {
        if (!keeps) appState.firstRunChats.promptTap.cancel()
    }
}
