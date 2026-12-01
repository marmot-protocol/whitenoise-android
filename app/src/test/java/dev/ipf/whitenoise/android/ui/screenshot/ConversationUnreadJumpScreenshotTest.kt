package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.ConversationUnreadBadge
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.reconcile
import dev.ipf.whitenoise.android.ui.conversation.ConversationJumpToNewestButton
import dev.ipf.whitenoise.android.ui.conversation.ConversationJumpToNewestOutcome
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollAnchor
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollCoordinator
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollMode
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineViewport
import dev.ipf.whitenoise.android.ui.conversation.LazyListConversationScrollWriter
import dev.ipf.whitenoise.android.ui.conversation.conversationTimelineListIndex
import dev.ipf.whitenoise.android.ui.conversation.isConversationItemTopAligned
import dev.ipf.whitenoise.android.ui.conversation.jumpToUnreadOrNewest
import dev.ipf.whitenoise.android.ui.conversation.readingStartLayout
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationNearBottom
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Visual and interaction contract for the two-stage unread jump (#1994). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ConversationUnreadJumpScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Pins the projection-backed badge rendered when paging has evicted the durable read watermark. */
    @Test
    fun offWindowReadAnchorRendersProjectedUnreadBadge() {
        val projectedUnreadCount = 93
        val badge =
            ConversationUnreadBadge().reconcile(
                timeline = listOf(receivedMessage("historical-1"), receivedMessage("historical-2")),
                readAnchorMessageId = "newest-read-message",
                projectionUnread = projectedUnreadCount,
                windowReachesTail = false,
            )
        assertEquals(ConversationUnreadBadge.Source.PROJECTION, badge.source)
        val unreadIncomingCount = badge.count
        assertEquals(projectedUnreadCount, unreadIncomingCount)

        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                Surface(modifier = Modifier.size(96.dp).testTag(OFF_WINDOW_ROOT_TAG)) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ConversationJumpToNewestButton(
                            unreadIncomingCount = unreadIncomingCount,
                            onClick = {},
                        )
                    }
                }
            }
        }

        composeRule
            .onNodeWithTag(OFF_WINDOW_ROOT_TAG)
            .captureRoboImage("src/test/snapshots/conversation_unread_jump_off_window_projection_dark.png")
    }

    /** Pins the `999+` cap (#2970) in dark theme: the badge widens past its two-digit circle without clipping. */
    @Test
    fun thousandUnreadRendersCappedBadgeDark() {
        renderBadgeOnly(unreadIncomingCount = 1000, darkTheme = true, fontScale = 1f)
        composeRule
            .onNodeWithTag(OFF_WINDOW_ROOT_TAG)
            .captureRoboImage("src/test/snapshots/conversation_unread_jump_capped_dark.png")
    }

    /** Pins the exact `999` boundary in light theme at 200% text, the widest label the badge must fit. */
    @Test
    fun nineHundredNinetyNineUnreadRendersExactBadgeLightLargeText() {
        renderBadgeOnly(unreadIncomingCount = 999, darkTheme = false, fontScale = 2f)
        composeRule
            .onNodeWithTag(OFF_WINDOW_ROOT_TAG)
            .captureRoboImage("src/test/snapshots/conversation_unread_jump_999_light_200.png")
    }

    /** Mounts only the jump button inside the off-window frame with the given count and theme. */
    private fun renderBadgeOnly(
        unreadIncomingCount: Int,
        darkTheme: Boolean,
        fontScale: Float,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, fontScale = fontScale) {
                Surface(modifier = Modifier.size(96.dp).testTag(OFF_WINDOW_ROOT_TAG)) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ConversationJumpToNewestButton(unreadIncomingCount = unreadIncomingCount, onClick = {})
                    }
                }
            }
        }
    }

    /** The first tap top-aligns an oversized unread row and only the second tap reaches the tail. */
    @Test
    fun oversizedVisibleUnreadTopAlignsBeforeSecondTapReachesTail() {
        // Start on the oversized unread row itself: reversed rows are reached by their newest edge, so it is
        // visible but not yet reading-start aligned, which is what the first tap has to correct.
        val coordinator =
            mountUnreadJump(
                unreadHeight = 520.dp,
                unreadLabel = "First unread message — taller than the viewport",
                initialFirstVisibleItemIndex = 6,
            )
        composeRule.onNodeWithTag(UNREAD_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(BUTTON_TAG).performClick()
        composeRule.waitForIdle()

        val listTop =
            composeRule
                .onNodeWithTag(LIST_TAG)
                .fetchSemanticsNode()
                .boundsInRoot.top
        val unreadTop =
            composeRule
                .onNodeWithTag(UNREAD_TAG)
                .fetchSemanticsNode()
                .boundsInRoot.top
        assertEquals(listTop, unreadTop, 1f)
        composeRule.runOnIdle {
            assertEquals(ConversationScrollMode.ReadingHistory(UNREAD_ID, 0), coordinator().mode)
        }
        composeRule
            .onNodeWithTag(ROOT_TAG)
            .captureRoboImage("src/test/snapshots/conversation_unread_jump_first_stage_dark.png")

        composeRule.onNodeWithTag(BUTTON_TAG).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(TAIL_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(BUTTON_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(ConversationScrollMode.FollowingTail, coordinator().mode)
        }
    }

    /**
     * A short unread row above the viewport reaches the top on the first tap too, instead of stopping by its newest
     * edge at the bottom and being mistaken for a clamped target that skips straight to the tail.
     */
    @Test
    fun shortUnreadBelowViewportTopAlignsBeforeSecondTapReachesTail() {
        val coordinator =
            mountUnreadJump(
                unreadHeight = 72.dp,
                unreadLabel = "First unread message",
                initialFirstVisibleItemIndex = 4,
                messageCount = 18,
            )
        // The newest rows sit below the reader, so the jump button shows, and the unread row lies a full viewport
        // above, so the tap measures it off screen.
        composeRule.onNodeWithTag(UNREAD_TAG).assertDoesNotExist()

        composeRule.onNodeWithTag(BUTTON_TAG).performClick()
        composeRule.waitForIdle()

        val listTop =
            composeRule
                .onNodeWithTag(LIST_TAG)
                .fetchSemanticsNode()
                .boundsInRoot.top
        val unreadTop =
            composeRule
                .onNodeWithTag(UNREAD_TAG)
                .fetchSemanticsNode()
                .boundsInRoot.top
        assertEquals(listTop, unreadTop, 1f)
        composeRule.runOnIdle {
            assertEquals(ConversationScrollMode.ReadingHistory(UNREAD_ID, 0), coordinator().mode)
        }
        composeRule
            .onNodeWithTag(ROOT_TAG)
            .captureRoboImage("src/test/snapshots/conversation_unread_jump_short_first_stage_dark.png")

        composeRule.onNodeWithTag(BUTTON_TAG).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(TAIL_TAG).assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(ConversationScrollMode.FollowingTail, coordinator().mode)
        }
    }

    /**
     * Mounts a reversed transcript whose fifth message is the first unread row, with the jump button wired to the
     * real coordinator, list writer and measured reading-start layout. Returns the coordinator it created.
     */
    @Suppress("LongMethod") // One vertical harness keeps the real list, button and outcome handling together.
    private fun mountUnreadJump(
        unreadHeight: Dp,
        unreadLabel: String,
        initialFirstVisibleItemIndex: Int,
        messageCount: Int = 10,
    ): () -> ConversationScrollCoordinator {
        lateinit var coordinator: ConversationScrollCoordinator
        val messages = (1..messageCount).map { "Message $it" }
        val unreadTimelineIndex = 4
        // Reversed emission: [newest row][messages, newest first][older header].
        val trailingRowCount = 1
        val unreadListIndex =
            conversationTimelineListIndex(
                timelineIndex = unreadTimelineIndex,
                timelineSize = messages.size,
                trailingRowCount = trailingRowCount,
            )
        val tailListIndex = 0

        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                Surface(modifier = Modifier.fillMaxWidth().height(420.dp).testTag(ROOT_TAG)) {
                    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialFirstVisibleItemIndex)
                    val scope = rememberCoroutineScope()
                    val viewport = remember(listState) { ConversationTimelineViewport(listState) }
                    var pendingUnreadId: String? by remember { mutableStateOf(UNREAD_ID) }
                    coordinator =
                        remember(listState) {
                            ConversationScrollCoordinator(
                                writer = LazyListConversationScrollWriter(listState),
                                initialMode = ConversationScrollMode.ReadingHistory("message-1", 0),
                            )
                        }
                    val nearBottom =
                        rememberConversationNearBottom(
                            listState = listState,
                            renderedTimelineSize = messages.size,
                            trailingRowCount = trailingRowCount,
                        )

                    Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize().testTag(LIST_TAG),
                            contentPadding = PaddingValues(bottom = 12.dp),
                            reverseLayout = true,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            item(key = "bottom-spacer") {
                                Text("Newest message", modifier = Modifier.padding(12.dp).testTag(TAIL_TAG))
                            }
                            itemsIndexed(
                                messages.asReversed(),
                                key = { index, _ -> "message-${messages.size - 1 - index}" },
                            ) { reversedIndex, label ->
                                val index = messages.size - 1 - reversedIndex
                                val isUnreadTarget = index == unreadTimelineIndex
                                Column(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .height(if (isUnreadTarget) unreadHeight else 72.dp)
                                            .background(
                                                if (isUnreadTarget) {
                                                    MaterialTheme.colorScheme.secondaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.surfaceVariant
                                                },
                                            ).then(
                                                if (isUnreadTarget) Modifier.testTag(UNREAD_TAG) else Modifier,
                                            ).padding(16.dp),
                                ) {
                                    Text(label, style = MaterialTheme.typography.titleMedium)
                                    if (isUnreadTarget) {
                                        Text(
                                            unreadLabel,
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                }
                            }
                            item(key = "older-loading") {
                                Text("Earlier messages", modifier = Modifier.padding(12.dp))
                            }
                        }

                        if (!nearBottom) {
                            ConversationJumpToNewestButton(
                                unreadIncomingCount = 6,
                                onClick = {
                                    scope.launch {
                                        val targetId = pendingUnreadId
                                        when (
                                            coordinator.jumpToUnreadOrNewest(
                                                pendingUnreadMessageId = targetId,
                                                resolveUnreadIndex = {
                                                    if (targetId == UNREAD_ID) unreadListIndex else null
                                                },
                                                isUnreadTopAligned = { isConversationItemTopAligned(listState, it) },
                                                readUnreadLayout = { viewport.readingStartLayout(it) },
                                                resolveTailIndex = { tailListIndex },
                                            )
                                        ) {
                                            ConversationJumpToNewestOutcome.UnreadStart -> {
                                                coordinator.settleReadingAt(
                                                    ConversationScrollAnchor(
                                                        listIndex = unreadListIndex,
                                                        pixelOffset = 0,
                                                        itemId = "msg:$UNREAD_ID",
                                                        messageId = UNREAD_ID,
                                                    ),
                                                )
                                                pendingUnreadId = null
                                            }
                                            ConversationJumpToNewestOutcome.Tail -> pendingUnreadId = null
                                            ConversationJumpToNewestOutcome.Cancelled -> Unit
                                        }
                                    }
                                },
                                modifier =
                                    Modifier
                                        .align(Alignment.BottomEnd)
                                        .padding(16.dp)
                                        .testTag(BUTTON_TAG),
                            )
                        }
                    }
                }
            }
        }
        return { coordinator }
    }

    /** Builds one retained received row so the screenshot exercises the real off-window count fallback. */
    private fun receivedMessage(id: String): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = id,
                    direction = "received",
                    groupIdHex = "group",
                    sender = "peer",
                    plaintext = "Historical message",
                    contentTokens =
                        MarkdownDocumentFfi(
                            truncated = false,
                            blocks = emptyList(),
                            blankLinesBefore = ByteArray(0),
                        ),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = null,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = 1uL,
                    receivedAt = 1uL,
                    sticker = null,
                ),
            status = MessageStatus.Received,
        )

    private companion object {
        const val OFF_WINDOW_ROOT_TAG = "conversation-unread-jump-off-window-root"
        const val ROOT_TAG = "conversation-unread-jump-root"
        const val LIST_TAG = "conversation-unread-jump-list"
        const val BUTTON_TAG = "conversation-unread-jump-button"
        const val UNREAD_TAG = "conversation-unread-jump-target"
        const val TAIL_TAG = "conversation-unread-jump-tail"
        const val UNREAD_ID = "message-5"
    }
}
