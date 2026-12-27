@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.navigation

import android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW
import androidx.annotation.StringRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.VerticalDragHandle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R

internal const val CHAT_PANE_HANDLE_TAG = "chat_pane_handle"

/** The handle's touch area. It is short, so swipes and scrolling above and below it still reach the panes. */
internal val ChatPaneHandleTouchSize = DpSize(48.dp, 72.dp)

/** The gap between the handle's mark and the safe edge it rests at when one pane fills the window. */
internal val ChatPaneHandleEdgeMargin = 8.dp

/**
 * The visible mark on the divider. It takes no input itself, [ChatPaneHandleTouchArea] over it does, so it drops the
 * minimum touch size Material reserves around it, which would push it off the edge and over a list row's date.
 */
@Composable
internal fun ChatPaneHandleMark(interactions: MutableInteractionSource) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        VerticalDragHandle(interactionSource = interactions)
    }
}

/**
 * The part of the divider a finger can take. Dragging moves the divider in [motion] and letting go chooses the
 * nearest stop in [stops]. The area is excluded from system gestures, so at a screen edge it is not taken for Back.
 * It lies over a pane and takes only drags, a tap or a hold goes to the button, message or row under it.
 * TalkBack gets one action for each other stop, named by what the window will then show.
 */
@Composable
internal fun ChatPaneHandleTouchArea(
    panes: ChatPanes,
    stops: ChatPaneStops,
    motion: ChatPaneMotion,
    interactions: MutableInteractionSource,
) {
    val offered by rememberUpdatedState(panes.offered)
    val description = stringResource(R.string.chat_pane_handle)
    val resources = LocalResources.current
    // Too narrow to show a message. A finger reaches the screen's edge before it can cover the last of the chat.
    val unreadableWidth = with(LocalDensity.current) { ChatPaneHandleTouchSize.width.toPx() }
    // A fold or a resize can remove the handle under a finger, which then never reports its release.
    DisposableEffect(motion, stops) {
        onDispose {
            motion.endDrag(emptyList())
            stops.dragging = false
            stops.heldOverConversation = false
        }
    }
    Box(
        Modifier
            .size(ChatPaneHandleTouchSize)
            .testTag(CHAT_PANE_HANDLE_TAG)
            .systemGestureExclusion()
            .pointerHoverIcon(PointerIcon(TYPE_HORIZONTAL_DOUBLE_ARROW))
            .chatPaneHandleDrag(
                interactions = interactions,
                onStart = {
                    motion.beginDrag()
                    stops.dragging = true
                },
                onMove = {
                    motion.dragBy(it, offered)
                    stops.heldOverConversation = motion.conversationWidth <= unreadableWidth
                },
                onEnd = {
                    motion.endDrag(offered)?.let { stops.chosen = it }
                    stops.dragging = false
                    stops.heldOverConversation = false
                },
            ).semantics {
                contentDescription = description
                customActions =
                    panes.offered.filter { it != panes.visible }.map { stop ->
                        CustomAccessibilityAction(resources.getString(stop.actionLabel)) {
                            stops.chosen = stop
                            true
                        }
                    }
            },
    )
}

/** What choosing this stop leaves on screen, as an accessibility action label. */
@get:StringRes
private val ChatPaneStop.actionLabel: Int
    get() =
        when (this) {
            ChatPaneStop.ListOnly -> R.string.chat_pane_show_list
            ChatPaneStop.Both -> R.string.chat_pane_show_both
            ChatPaneStop.ConversationOnly -> R.string.chat_pane_show_chat
        }
