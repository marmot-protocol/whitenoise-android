package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.common.NativePageHeaderMotion
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.nativePageBodyPresence

/** The conversation header settles upward by this distance while it fades in. */
internal val CONVERSATION_ROUTE_HEADER_TRAVEL = 12.dp

/**
 * Header opacity on the same intrinsic clock as the body (list = 0, conversation = 1).
 * The outgoing header clears before the incoming one appears, so the two never overlap.
 * Only the [owner] chat draws a conversation header; a direct switch shows only the current header.
 */
internal fun conversationRouteHeaderPresence(
    visibility: Float,
    conversationRoute: Boolean,
    current: Boolean,
    owner: Boolean,
    direct: Boolean,
): Float =
    when {
        direct -> if (current) 1f else 0f
        conversationRoute && !owner -> 0f
        else -> nativePageBodyPresence(visibility, conversationRoute)
    }

/** Fraction of [CONVERSATION_ROUTE_HEADER_TRAVEL] still below rest; the list header stays in place. */
internal fun conversationRouteHeaderTravel(
    presence: Float,
    conversationRoute: Boolean,
): Float = if (conversationRoute) 1f - presence.coerceIn(0f, 1f) else 0f

/**
 * The header band runs from the reported top bar down to the body, so rows between them
 * (folder pills, playback strip, notices) fade with the bar instead of cutting.
 */
@Suppress("LongParameterList")
internal fun conversationRouteHeaderMotion(
    header: Rect?,
    body: Rect?,
    visibility: Float,
    conversationRoute: Boolean,
    current: Boolean,
    owner: Boolean,
    direct: Boolean,
    travelPx: Float,
): NativePageHeaderMotion? {
    if (header == null || header.isEmpty) return null
    val bottom = body?.top?.takeIf { it >= header.bottom } ?: header.bottom
    val presence = conversationRouteHeaderPresence(visibility, conversationRoute, current, owner, direct)
    return NativePageHeaderMotion(
        bounds = Rect(header.left, header.top, header.right, bottom),
        presence = presence,
        offsetY = travelPx * conversationRouteHeaderTravel(presence, conversationRoute),
    )
}

/** Reports the route's top bar so the retained route can fade it with its body instead of cutting it. */
@Composable
internal fun Modifier.conversationRouteHeaderMotion(): Modifier {
    val motion = LocalConversationBodyMotion.current ?: return this
    val view = LocalView.current
    DisposableEffect(motion) { onDispose { motion.nativeBody.header = null } }
    return onGloballyPositioned { motion.nativeBody.header = it.motionBoundsOnScreen(view) }
}

/**
 * Sends [event] to the route owner and audits the result. A Settings-only event is dropped while no account owns
 * the section, because master's section writes are ignored then. An event that opens a conversation also brings it
 * on screen when the chat list fills the window, unless [reveal] is false because nobody asked to see it.
 */
internal fun MainShellStateHolder.dispatchShellNav(
    event: ShellNavEvent,
    reveal: Boolean = event.requestedConversation != null,
) {
    if (event !is ShellNavEvent.SectionOnly || sectionState.hasOwner) {
        // Retire a share even if the user leaves its destination before the chat list has loaded.
        val leavesTarget =
            event is ShellNavEvent.AccountSwitched && event.previous == pendingStagedShareOpen?.accountRef
        if (leavesTarget || event is ShellNavEvent.OpenSettings) pendingStagedShareOpen = null
        if (event is ShellNavEvent.OpenSettings) listInput.changed()
        if (reveal) revealRequestedTranscript(event)
        shellNavigator.dispatch(event)
        if (reveal) paneStops.revealConversation()
    }
    auditShellRoute(event.eventName)
}

/** Audits the route owner's stack and the section this holder would save for it. */
internal fun MainShellStateHolder.auditShellRoute(origin: String) {
    ShellRouteAudit.check(origin, shellNavigator.stack, sectionState.persistenceProblem())
}

/** The route entry for [item] opened with [open], bound to its pinned account or else to the route owner. */
internal fun MainShellStateHolder.conversationRoute(
    item: ChatListItem,
    open: ConversationOpenContext,
): ShellRoute.Conversation =
    ShellRoute.Conversation(
        accountRef = open.pinnedAccountRef ?: routeOwnerAccountRef.orEmpty(),
        groupIdHex = item.group.groupIdHex,
        open = open,
        item = item,
    )

/**
 * The route for [item] restored after process death, owned by [accountRef], the account its saved key was just
 * validated against. It does not read the route owner, which a fresh holder may not have bound yet. The page of
 * [openedFromAgent], when a chat came from one, is still the step before it.
 */
internal fun restoredConversationRoute(
    item: ChatListItem,
    accountRef: String,
    openedFromAgent: String? = null,
): ShellRoute.Conversation =
    ShellRoute.Conversation(
        accountRef = accountRef,
        groupIdHex = item.group.groupIdHex,
        open = ConversationOpenContext(openedFromAgent = openedFromAgent),
        item = item,
    )
