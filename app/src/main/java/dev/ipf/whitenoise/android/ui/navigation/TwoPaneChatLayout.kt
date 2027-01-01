@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.HostDefaultKey
import androidx.compose.runtime.HostDefaultProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LocalHostDefaultProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationEventDispatcherOwnerHostDefaultKey
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.LocalWindowFolds
import dev.ipf.whitenoise.android.ui.common.LocalWindowLayout
import dev.ipf.whitenoise.android.ui.common.WindowFold
import dev.ipf.whitenoise.android.ui.common.WindowHeightClass
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.keyboard.ChatPaneKeyOwner
import dev.ipf.whitenoise.android.ui.keyboard.chatPaneKeyInput
import dev.ipf.whitenoise.android.ui.keyboard.rememberChatPaneKeyOwner
import kotlin.math.abs

internal const val TWO_PANE_LIST_TAG = "two_pane_list"
internal const val CONVERSATION_PANE_PLACEHOLDER_TAG = "conversation_pane_placeholder"

/**
 * Whether a main destination (usually the chat list) is on screen beside the conversation.
 * That pane is then the way back, so the conversation header drops its back arrow, as in Material's
 * list-detail layout. System Back is unchanged: beside the list it leaves the app, as it does from the
 * list (#3685).
 */
internal val LocalChatListBesideConversation = compositionLocalOf { false }

/**
 * Places the chat list beside the conversation when [twoPane] is set; [chatPaneSplit] decides
 * the proportions and keeps both panes off a half-open hinge.
 *
 * The conversation pane keeps the same composition position whether or not the list is shown, so
 * crossing the two-pane width or folding keeps the open conversation, its scroll position and its
 * draft.
 *
 * Side by side, each pane touches only one outer edge, so a camera cutout or navigation bar on the
 * other edge must not pad it: the list drops the end-side inset and the conversation the start-side.
 * The split leaves room for the inset each pane keeps, so a cutout beside the list does not shrink
 * the list's rows.
 *
 * Side by side, the pane holding focus (or pressed last) owns the hardware keyboard's in-chat search (#4005).
 *
 * [panes] names the panes on screen and [stops] takes the stop a person drags the divider to (#6449). Both panes
 * stay composed and measured at every stop, so a hidden one keeps its scroll, draft, playback and recording. It is
 * not placed, which takes it out of touch, TalkBack and focus traversal, and it does not receive Back.
 */
@Composable
internal fun TwoPaneChatFrame(
    twoPane: Boolean,
    listPane: @Composable () -> Unit,
    panes: ChatPanes = ChatPanes(room = twoPane, visible = ChatPaneStop.Both),
    stops: ChatPaneStops = remember { ChatPaneStops() },
    conversationPane: @Composable () -> Unit,
) {
    val listShown = twoPane && panes.listShown
    val conversationShown = !twoPane || panes.conversationShown
    // A hinge fixes the split. Folding starts from it at once, the panes must not slide across the hinge.
    val adjustable = panes.offered.isNotEmpty()
    val motion = remember(twoPane, adjustable) { ChatPaneMotion(panes.visible) }
    val keyOwner = rememberChatPaneKeyOwner(listShown, conversationShown)
    ChatPaneSettleEffect(motion, panes.visible, keyOwner)
    val handleInteractions = remember { MutableInteractionSource() }
    val safeDrawing = WindowInsets.safeDrawing
    val afterList = remember(motion, safeDrawing) { motion.neighbourInsets(safeDrawing, list = true) }
    val beforeConversation = remember(motion, safeDrawing) { motion.neighbourInsets(safeDrawing, list = false) }
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            if (twoPane) {
                Box(
                    motion
                        .clipList(Modifier)
                        .consumeWindowInsets(afterList)
                        .chatPaneKeyInput(keyOwner, list = true)
                        .testTag(TWO_PANE_LIST_TAG),
                ) {
                    ChatPaneBackScope(listShown, listPane)
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Box(
                Modifier
                    .chatPaneKeyInput(keyOwner, list = false)
                    .then(if (twoPane) Modifier.consumeWindowInsets(beforeConversation) else Modifier),
            ) {
                CompositionLocalProvider(LocalChatListBesideConversation provides (twoPane && panes.both)) {
                    ChatPaneBackScope(conversationShown, conversationPane)
                }
            }
            if (twoPane && adjustable) {
                ChatPaneHandleMark(handleInteractions)
                ChatPaneHandleTouchArea(panes, stops, motion, handleInteractions)
            }
        },
        measurePolicy = rememberChatPaneMeasurePolicy(motion, safeDrawing),
    )
}

/** Moves the divider to [visible] whenever that changes or a finger lets go, and takes focus out of a hidden pane. */
@Composable
private fun ChatPaneSettleEffect(
    motion: ChatPaneMotion,
    visible: ChatPaneStop,
    keyOwner: ChatPaneKeyOwner,
) {
    val animate = rememberSystemAnimationsEnabled()
    val focusManager = LocalFocusManager.current
    LaunchedEffect(motion, visible, motion.dragging, motion.releases) { motion.settle(visible, animate) }
    // Runs as the change is applied, before the key owner forgets which pane had focus.
    DisposableEffect(motion, visible) {
        val hiddenPaneFocused =
            when (visible) {
                ChatPaneStop.ListOnly -> keyOwner.conversationFocused
                ChatPaneStop.Both -> false
                ChatPaneStop.ConversationOnly -> keyOwner.listFocused
            }
        // A field that keeps focus off screen would keep the keyboard open and receive what is typed.
        if (hiddenPaneFocused) focusManager.clearFocus()
        onDispose {}
    }
}

/**
 * Delivers system Back to [content] only while its pane is [shown]. A hidden screen must not consume it.
 *
 * The pane's dispatcher replaces the window's default instead of being provided as
 * `LocalNavigationEventDispatcherOwner`. A provided owner also reaches the sheets and dialogs the pane opens, whose
 * own windows receive Back, so they would never see it. Each window sets its own defaults, so those keep theirs.
 */
@Composable
internal fun ChatPaneBackScope(
    shown: Boolean,
    content: @Composable () -> Unit,
) {
    val window = LocalHostDefaultProvider.current
    val owner = rememberNavigationEventDispatcherOwner(enabled = shown)
    val pane = remember(window, owner) { ChatPaneHostDefaults(window, owner) }
    CompositionLocalProvider(LocalHostDefaultProvider provides pane, content = content)
}

/** The [window]'s own defaults, with Back going through the pane's [owner]. */
private class ChatPaneHostDefaults(
    private val window: HostDefaultProvider,
    private val owner: NavigationEventDispatcherOwner,
) : HostDefaultProvider {
    /** Returns the pane's owner for Back and the window's default for everything else. */
    @Suppress("UNCHECKED_CAST")
    override fun <T> getHostDefault(key: HostDefaultKey<T>): T =
        if (key === NavigationEventDispatcherOwnerHostDefaultKey) owner as T else window.getHostDefault(key)
}

/** Remembers the frame's layout, which alone reads the divider's position while it moves. */
@Composable
private fun rememberChatPaneMeasurePolicy(
    motion: ChatPaneMotion,
    safeDrawing: WindowInsets,
): MeasurePolicy {
    val shortWindow = LocalWindowLayout.current.heightClass == WindowHeightClass.Compact
    val folds = LocalWindowFolds.current.upright
    val windowWidthPx = LocalWindowInfo.current.containerSize.width
    return remember(motion, safeDrawing, shortWindow, folds, windowWidthPx) {
        chatPaneMeasurePolicy(motion, safeDrawing, shortWindow, folds, windowWidthPx)
    }
}

/** Measures one pane at the full size, or both panes around the divider with the handle above them. */
private fun chatPaneMeasurePolicy(
    motion: ChatPaneMotion,
    safeDrawing: WindowInsets,
    shortWindow: Boolean,
    folds: List<WindowFold>,
    windowWidthPx: Int,
) = MeasurePolicy { measurables, constraints ->
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    if (measurables.size == 1) {
        val conversation = measurables.single().measure(Constraints.fixed(width, height))
        return@MeasurePolicy layout(width, height) { conversation.placeRelative(0, 0) }
    }
    val (list, divider, conversation) = measurables
    val dividerPlaceable = divider.measure(Constraints(minHeight = height, maxHeight = height))
    // Fold bounds and window insets are in window coordinates, so they only apply while the frame spans the window.
    val spansWindow = abs(width - windowWidthPx) <= 1
    val left = if (spansWindow) safeDrawing.getLeft(this, layoutDirection) else 0
    val right = if (spansWindow) safeDrawing.getRight(this, layoutDirection) else 0
    val ltr = layoutDirection == LayoutDirection.Ltr
    val proportion = PaneProportion(shortWindow, if (ltr) left else right, if (ltr) right else left)
    val split =
        chatPaneSplit(
            width = width,
            dividerWidth = dividerPlaceable.width,
            proportion = proportion,
            folds = folds.takeIf { spansWindow }.orEmpty(),
            layoutDirection = layoutDirection,
        )
    val track = ChatPaneTrack(width, split)
    val listEnd = motion.measuredListEnd(track)
    val conversationStart = track.conversationStart(listEnd)
    val listPlaceable = list.measure(Constraints.fixed(motion.listContentWidth(track, listEnd), height))
    val conversationWidth = motion.conversationContentWidth(track, width - conversationStart)
    val conversationPlaceable = conversation.measure(Constraints.fixed(conversationWidth, height))
    val handle = measurables.drop(HANDLE_INDEX).map { it.measure(Constraints(maxWidth = width, maxHeight = height)) }
    layout(width, height) {
        if (listEnd > 0) listPlaceable.placeRelative(0, 0)
        dividerPlaceable.placeRelative(listEnd, 0)
        if (conversationStart < width) conversationPlaceable.placeRelative(conversationStart, 0)
        handle.forEachIndexed { index, part ->
            // The mark rests nearer the edge than its touch area.
            val margin = if (index == 0) ChatPaneHandleEdgeMargin.roundToPx() else 0
            val x =
                track.controlStart(listEnd, part.width, proportion.listInset, proportion.conversationInset, margin)
            part.placeRelative(x, handleTop(part.height, height, safeDrawing))
        }
    }
}

/** Centres a handle part [size] pixels tall between the system bars, and above the keyboard while it is open. */
private fun Density.handleTop(
    size: Int,
    height: Int,
    safeDrawing: WindowInsets,
): Int {
    val top = safeDrawing.getTop(this)
    val middle = top + (height - top - safeDrawing.getBottom(this)) / 2
    return (middle - size / 2).coerceIn(0, maxOf(0, height - size))
}

/** The handle's mark and touch area follow the list, the divider and the conversation in the frame's content. */
private const val HANDLE_INDEX = 3

/** Fills the conversation pane while no chat is open. Its hint shows only beside the list it points to. */
@Composable
internal fun ConversationPanePlaceholder(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag(CONVERSATION_PANE_PLACEHOLDER_TAG),
        contentAlignment = Alignment.Center,
    ) {
        if (LocalChatListBesideConversation.current) {
            Text(
                text = stringResource(R.string.conversation_pane_placeholder),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
