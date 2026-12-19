package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LongState
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListHeadReadiness
import dev.ipf.whitenoise.android.state.ChatListHeadTarget
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.chatListHeadReadiness
import dev.ipf.whitenoise.android.state.chatListHeadTarget
import dev.ipf.whitenoise.android.state.returnChatListToTop
import dev.ipf.whitenoise.android.state.returnChatListToTopFrame
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseContentMaxWidth
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.navigation.FloatingControlDisc
import dev.ipf.whitenoise.android.ui.navigation.FloatingControlGap
import dev.ipf.whitenoise.android.ui.navigation.FloatingControlVisibility
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationCapsuleClearance
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class ChatListJumpToTop(
    val visible: State<Boolean>,
    val onClick: () -> Unit,
)

/** Owns the control's visibility and each tap until the next tap, reader drag or dataset change. */
@Suppress("LongParameterList")
@Composable
internal fun rememberChatListJumpToTop(
    listState: LazyListState,
    controller: ChatsController,
    view: ChatListViewFfi,
    datasetKey: ChatListDatasetKey,
    viewportOwner: ChatListViewportOwner,
    gestureGeneration: LongState,
    targetsPlainWindow: Boolean,
    hasEarlierChats: Boolean,
    onScrollStarted: () -> Unit,
): ChatListJumpToTop {
    val visible = rememberChatListJumpToTopVisible(listState, controller, viewportOwner, view, hasEarlierChats)
    val scope = key(listState, controller, view, datasetKey, targetsPlainWindow) { rememberCoroutineScope() }
    val action = remember(scope) { ChatListJumpToTopAction() }
    val onClick: () -> Unit = {
        action.running?.cancel()
        val gestureAtTap = gestureGeneration.longValue
        onScrollStarted()
        action.running =
            scope.launch {
                coroutineScope {
                    /** A drag starts a new viewport owner, even if it ends before the window reply. */
                    fun ownsGesture() = gestureGeneration.longValue == gestureAtTap

                    val jump =
                        launch jump@{
                            if (!ownsGesture()) return@jump
                            val head = if (targetsPlainWindow) controller.chatListHeadTarget(view) else null
                            if (head != null) {
                                if (controller.awaitChatListHead(view, head) && ownsGesture()) {
                                    listState.requestScrollToItem(0)
                                }
                            } else {
                                // Deep lists animate the final viewport, regardless of how far the reader scrolled.
                                if (listState.firstVisibleItemIndex > CHAT_LIST_JUMP_TO_TOP_SNAP_INDEX) {
                                    listState.scrollToItem(CHAT_LIST_JUMP_TO_TOP_SNAP_INDEX)
                                }
                                listState.animateScrollToItem(0)
                                if (ownsGesture()) controller.returnChatListToTop(view)
                            }
                        }
                    val retirement =
                        launch {
                            snapshotFlow { ownsGesture() }.first { !it }
                            jump.cancel()
                        }
                    jump.join()
                    retirement.cancel()
                }
            }
    }
    return ChatListJumpToTop(visible, onClick)
}

private class ChatListJumpToTopAction {
    var running: Job? = null
}

/** Requests the true head before moving the list, then waits for the matching projected window. */
@Suppress("ReturnCount") // A retired window or presentation timeout ends this tap.
private suspend fun ChatsController.awaitChatListHead(view: ChatListViewFfi, initial: ChatListHeadTarget): Boolean {
    var pendingProjection = initial.mark.takeUnless { initial.needsReturn }
    repeat(CHAT_LIST_JUMP_HEAD_ATTEMPTS) {
        val mark = pendingProjection ?: returnChatListToTopFrame(view) ?: return false
        pendingProjection = null
        val readiness =
            withTimeoutOrNull(CHAT_LIST_JUMP_HEAD_TIMEOUT_MILLIS) {
                var ready: ChatListHeadReadiness? = null
                while (ready == null) {
                    ready = snapshotFlow { chatListHeadReadiness(view, mark) }.filterNotNull().first()
                    if (ready == ChatListHeadReadiness.Presented) {
                        // Let the new projection reach LazyColumn's item provider before overriding its key anchor.
                        withFrameNanos { }
                        ready = chatListHeadReadiness(view, mark)
                    }
                }
                ready
            }
        when (readiness) {
            ChatListHeadReadiness.Presented -> return true
            ChatListHeadReadiness.Retry -> Unit
            ChatListHeadReadiness.Retired, null -> return false
        }
    }
    return false
}

/**
 * Jump-to-top control (#413): the top of the bottom-end floating stack. It rests just above the
 * navigation bar and lifts above the dictation capsule and the pen, centred on the pen's column, so
 * it never overlaps either of them.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ChatListJumpToTopControl(
    visible: () -> Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        val paneInset = ((maxWidth - WhiteNoiseContentMaxWidth) / 2).coerceAtLeast(0.dp)
        FloatingControlVisibility(
            visible = visible(),
            motionEnabled = rememberSystemAnimationsEnabled(),
            modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = paneInset + JUMP_TO_TOP_END_INSET, bottom = FloatingControlGap)
                    .floatingDictationCapsuleClearance(clearColumnObstacles = true),
        ) {
            ChatListJumpToTopButton(onClick = onClick)
        }
    }
}

/** The chat list's jump-to-top control: the shared floating disc. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatListJumpToTopButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FloatingControlDisc(
        icon = painterResource(R.drawable.ic_jump_to_edge),
        contentDescription = stringResource(R.string.scroll_to_top),
        onClick = onClick,
        modifier = modifier,
    )
}

// Centres the 42dp jump control on the 48dp pen, which the Scaffold insets 16dp from the end edge:
// 19 + 42 / 2 == 16 + 48 / 2.
internal val JUMP_TO_TOP_END_INSET = 19.dp

private const val CHAT_LIST_JUMP_HEAD_ATTEMPTS = 3
private const val CHAT_LIST_JUMP_HEAD_TIMEOUT_MILLIS = 1_000L
