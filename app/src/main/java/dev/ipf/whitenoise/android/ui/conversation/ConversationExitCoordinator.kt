package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.state.WarmResumeConversationPhase
import dev.ipf.whitenoise.android.state.WarmResumeTrace
import dev.ipf.whitenoise.android.ui.common.activity

/**
 * Serializes the transition from a mounted conversation to the chat list.
 *
 * Clears composer focus, requests IME dismissal, and invokes navigation immediately so pressing Back
 * with the keyboard open never stalls waiting for an IME inset callback.
 */
internal class ConversationExitCoordinator {
    private var completing = false

    /** Dismisses the IME concurrently with immediate focus clearing and navigation back to the chat list. */
    fun requestExit(
        @Suppress("UNUSED_PARAMETER") imeIsOpen: Boolean,
        hideIme: () -> Unit,
        clearComposerFocus: () -> Unit,
        navigate: () -> Unit,
    ) {
        if (completing) return
        completing = true
        try {
            clearComposerFocus()
            hideIme()
            navigate()
        } finally {
            completing = false
        }
    }
}

/** Remembers a Back exit that clears focus, hides the IME concurrently, and routes to Chats immediately. */
@Composable
internal fun rememberConversationExitHandler(
    identity: Any? = Unit,
    imeIsOpen: () -> Boolean,
    routeToChatList: () -> Unit,
): () -> Unit {
    val focusManager = LocalFocusManager.current
    val view = LocalView.current
    val imeController =
        remember(view) {
            val activity = requireNotNull(view.context.activity())
            WindowCompat.getInsetsController(activity.window, view)
        }
    val currentImeIsOpen = rememberUpdatedState(imeIsOpen)
    val currentRouteToChatList = rememberUpdatedState(routeToChatList)
    val coordinator = remember(identity) { ConversationExitCoordinator() }

    return remember(coordinator, focusManager) {
        {
            InteractionPerformance.begin(PerformanceInteraction.BACK_TO_LIST)
            coordinator.requestExit(
                imeIsOpen = currentImeIsOpen.value(),
                hideIme = { imeController.hide(WindowInsetsCompat.Type.ime()) },
                clearComposerFocus = { focusManager.clearFocus(force = true) },
                navigate = { currentRouteToChatList.value() },
            )
        }
    }
}

/**
 * Leaves the conversation through [exitRoute] after cancelling a pending foreground restore and settling the staged
 * attachments of the latest composition. The screen builds [staged] anew each pass; reading it through a state keeps
 * one exit per route, so the bars that take it skip when an incoming message recomposes the screen.
 */
@Composable
internal fun rememberConversationExit(
    scrollCoordinator: ConversationScrollCoordinator,
    staged: ConversationStagedAttachments,
    exitRoute: () -> Unit,
): () -> Unit {
    val currentStaged = rememberUpdatedState(staged)
    return remember(scrollCoordinator, exitRoute) {
        {
            scrollCoordinator.cancelForegroundRestoreForUserIntent()
            WarmResumeTrace.conversationPhase(WarmResumeConversationPhase.NavigationRequested)
            currentStaged.value.onExit()
            exitRoute()
        }
    }
}

/** Back may restore a prior details page. A completed background action always returns to Chats. */
internal data class ConversationExits(
    val back: () -> Unit,
    val returnToChats: () -> Unit,
)

/** Shares conversation cleanup while keeping the Back and return-to-Chats destinations distinct. */
@Composable
@Suppress("LongParameterList")
internal fun rememberConversationExits(
    identity: Any,
    imeIsOpen: () -> Boolean,
    onBack: () -> Unit,
    onReturnToChats: () -> Unit,
    surfaceState: ConversationSurfaceState,
    scrollCoordinator: ConversationScrollCoordinator,
    staged: ConversationStagedAttachments,
    dismissComposer: () -> Unit,
): ConversationExits {
    val backRoute = rememberConversationExitHandler(identity, imeIsOpen, onBack)
    val chatsRoute = rememberConversationExitHandler(identity, imeIsOpen, onReturnToChats)
    return ConversationExits(
        back = rememberProfileJumpExit(surfaceState, scrollCoordinator, staged, backRoute, dismissComposer),
        returnToChats = rememberConversationExit(scrollCoordinator, staged, chatsRoute),
    )
}
