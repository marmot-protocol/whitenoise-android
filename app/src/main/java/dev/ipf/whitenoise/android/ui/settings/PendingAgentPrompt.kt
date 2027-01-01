package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.keepsPendingPrompt
import dev.ipf.whitenoise.android.ui.findActivity
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.ShellNavigator
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute

/**
 * Finishes the Copy or Share tap that created the account, once its [prompt] exists and the page had a frame. The tap
 * belongs to this visit: leaving the page calls [onLeave], while a recreated activity shows the same visit again and
 * keeps it. When the Copy and Share row is below a short window, [list] scrolls to it, so the copy confirmation under
 * it is seen. The row follows [rowsAbove] agent rows and the intro.
 */
@Composable
internal fun PendingAgentPromptEffect(
    prompt: String?,
    list: LazyListState,
    rowsAbove: Int,
    takePending: () -> AgentPromptAction?,
    onLeave: () -> Unit,
    onAction: (AgentPromptAction) -> Unit,
) {
    val activity = LocalContext.current.findActivity()
    val leave = rememberUpdatedState(onLeave)
    val promptRow = rememberUpdatedState(rowsAbove + PROMPT_ROW)
    DisposableEffect(activity) {
        onDispose { if (activity?.isChangingConfigurations != true) leave.value() }
    }
    LaunchedEffect(prompt) {
        if (prompt == null) return@LaunchedEffect
        // The tap keeps waiting until the page had a frame. That frame also lays the list out for the check below.
        withFrameNanos { }
        val action = takePending() ?: return@LaunchedEffect
        onAction(action)
        val shown = list.layoutInfo.visibleItemsInfo.any { it.index == promptRow.value }
        if (action == AgentPromptAction.Copy && !shown) list.scrollToItem(promptRow.value)
    }
}

/**
 * Drops a waiting Copy or Share when the app locks, signs out, shows another account or has an [incomingShare] from
 * another app, whichever page is open. The share picker covers AI agents without replacing its route. The tap is also
 * dropped once another route replaces the AI agents page that Chats opened for it, even before that page was drawn.
 */
@Composable
internal fun PendingAgentPromptGuard(
    appState: WhiteNoiseAppState,
    navigator: ShellNavigator,
    incomingShare: Boolean,
) {
    val setup = appState.firstRunChats
    val queued = setup.pendingAction != null
    val visiting = (navigator.stack.last() as? ShellRoute.Settings)?.detail == SettingsDetail.AiAgents
    val keeps = appState.keepsPendingPrompt() && !incomingShare && (visiting || queued)
    // Not a LaunchedEffect: that starts after this frame, when the page may already have run the tap.
    DisposableEffect(keeps, queued) {
        if (!keeps) setup.promptTap.cancel()
        onDispose { }
    }
}

/** The Copy and Share row's place below any agents once the public key is known: only the intro is above it. */
private const val PROMPT_ROW = 1
