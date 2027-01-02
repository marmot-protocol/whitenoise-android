package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * Publishes notification ownership only for the visible timeline on the stable
 * shell route. Account changes can leave the old selection alive for one
 * composition, and an outgoing screen can remain composed for its animation;
 * matching selected/rendered IDs, timeline visibility, and route stability
 * prevents either stale surface from dismissing another account's cards.
 *
 * While [openDismissalHeld], as while an inbound chat link resolves (#4186), ownership is still published but with
 * `dismissOpened = false`, so a shell that remounts after unlock does not clear the cards of the chat the link may
 * leave. Releasing the hold publishes nothing by itself; the next ownership change dismisses as usual.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // Unit-returning Compose effects use component-style names.
internal fun ConversationNotificationOwnershipEffect(
    selectedChatId: String?,
    selectedGroupIdHex: String?,
    renderedChatId: String?,
    renderedAccountRef: String?,
    navigationAccountStable: Boolean,
    timelineVisible: Boolean,
    openDismissalHeld: Boolean = false,
    onRouteChanged: ((accountRef: String?, groupIdHex: String?) -> Unit)? = null,
    onOwnershipChanged: (accountRef: String?, groupIdHex: String?, dismissOpened: Boolean) -> Unit,
) {
    val routeAccountRef =
        renderedAccountRef.takeIf {
            navigationAccountStable &&
                selectedChatId != null &&
                selectedChatId == renderedChatId
        }
    val route =
        ConversationNotificationOwnership(
            accountRef = routeAccountRef,
            groupIdHex = selectedGroupIdHex.takeIf { routeAccountRef != null },
        )
    val resolvedAccountRef = routeAccountRef.takeIf { timelineVisible }
    val ownership =
        ConversationNotificationOwnership(
            accountRef = resolvedAccountRef,
            groupIdHex = selectedGroupIdHex.takeIf { resolvedAccountRef != null },
        )
    val currentOnOwnershipChanged by rememberUpdatedState(onOwnershipChanged)
    val currentOnRouteChanged by rememberUpdatedState(onRouteChanged)
    val lastPublishedOwnership = remember { arrayOfNulls<ConversationNotificationOwnership>(1) }
    val lastPublishedRoute = remember { arrayOfNulls<ConversationNotificationOwnership>(1) }
    // Ownership is part of the committed UI state. Publish it synchronously
    // after a successful composition instead of queueing a coroutine that can
    // lag behind an already-visible conversation on a saturated dispatcher.
    SideEffect {
        if (lastPublishedRoute[0] != route) {
            lastPublishedRoute[0] = route
            currentOnRouteChanged?.invoke(route.accountRef, route.groupIdHex)
        }
        if (lastPublishedOwnership[0] != ownership) {
            lastPublishedOwnership[0] = ownership
            currentOnOwnershipChanged(ownership.accountRef, ownership.groupIdHex, !openDismissalHeld)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (lastPublishedRoute[0] != null) {
                lastPublishedRoute[0] = null
                currentOnRouteChanged?.invoke(null, null)
            }
        }
    }
}

/** Bridges [MainShell] route and timeline visibility to both notification ownership and open-route tracking. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun MainShellConversationOwnershipEffect(
    appState: WhiteNoiseAppState,
    selectedChatId: String?,
    selectedGroupIdHex: String?,
    renderedChatId: String?,
    renderedAccountRef: String?,
    navigationAccountStable: Boolean,
    timelineVisible: Boolean,
    openDismissalHeld: Boolean = false,
) {
    ConversationNotificationOwnershipEffect(
        selectedChatId = selectedChatId,
        selectedGroupIdHex = selectedGroupIdHex,
        renderedChatId = renderedChatId,
        renderedAccountRef = renderedAccountRef,
        navigationAccountStable = navigationAccountStable,
        timelineVisible = timelineVisible,
        openDismissalHeld = openDismissalHeld,
        onRouteChanged = appState.conversationControllers::setOpenConversationRoute,
    ) { accountRef, groupIdHex, dismissOpened ->
        appState.setActiveConversationFromUi(accountRef, groupIdHex, dismissOpened)
    }
}

/** Clears both notification ownership and open-route tracking when leaving a conversation or disposing [MainShell]. */
internal fun clearMainShellConversationOwnership(appState: WhiteNoiseAppState) {
    appState.clearActiveConversation()
    appState.conversationControllers.setOpenConversationRoute(null, null)
}

/** Releases the outgoing conversation's ownership and prepares Chats before its first return frame. */
internal fun beginMainShellConversationBack(
    appState: WhiteNoiseAppState,
    chats: ChatsController,
    navigation: ShellNavigationState,
): ShellNavigationState {
    clearMainShellConversationOwnership(appState)
    // The first return frame already needs the optimistic preview in its final recency slot (#900).
    chats.setChatListVisible(true)
    return reduceShellNavigation(navigation, ShellNavigationEvent.ConversationBackedOut).state
}

private data class ConversationNotificationOwnership(
    val accountRef: String?,
    val groupIdHex: String?,
)
