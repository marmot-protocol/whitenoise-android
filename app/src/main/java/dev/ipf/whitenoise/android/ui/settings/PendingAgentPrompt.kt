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
 * Finishes the Copy or Share tap that created the account, once its [prompt] exists. The tap belongs to this visit:
 * leaving the page calls [onLeave], while a recreated activity shows the same visit again and keeps it. When the
 * Copy and Share row is below a short window, [list] scrolls to it, so the copy confirmation under it is seen.
 */
@Composable
internal fun PendingAgentPromptEffect(
    prompt: String?,
    list: LazyListState,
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
        val action = (if (prompt != null) takePending() else null) ?: return@LaunchedEffect
        onAction(action)
        // The first frame lays the list out; before that no row counts as visible.
        withFrameNanos { }
        val shown = list.layoutInfo.visibleItemsInfo.any { it.index == PROMPT_ROW }
        if (action == AgentPromptAction.Copy && !shown) list.scrollToItem(PROMPT_ROW)
    }
}

/**
 * Drops a waiting Copy or Share when the app locks, signs out or shows another account, whichever page is open, and
 * once Chats has handed it to an AI agents page that another route replaces, even before that page was drawn.
 */
@Composable
internal fun PendingAgentPromptGuard(
    appState: WhiteNoiseAppState,
    navigator: ShellNavigator,
) {
    val visiting = (navigator.stack.last() as? ShellRoute.Settings)?.detail == SettingsDetail.AiAgents
    val keeps = appState.keepsPendingPrompt() && (visiting || appState.firstRunChats.pendingAction != null)
    LaunchedEffect(keeps) {
        if (!keeps) appState.firstRunChats.promptTap.cancel()
    }
}

/** The Copy and Share row's place in the list once the public key is known: only the intro is above it. */
private const val PROMPT_ROW = 1
