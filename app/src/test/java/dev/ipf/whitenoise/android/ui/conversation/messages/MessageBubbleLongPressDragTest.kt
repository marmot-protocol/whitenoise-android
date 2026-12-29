package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.rightClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.common.rememberedMessageBubbleTime
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.MsgMediaBubble
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appMessageRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageBubbleLongPressDragTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun receivedUncaptionedFileUsesOnlyTheFileCardTimestamp() {
        val timestampText = renderFileMessage(fileTimelineMessage(mine = false))
        composeRule
            .onAllNodesWithText(timestampText, useUnmergedTree = true)
            .assertCountEquals(1)
    }

    @Test
    fun sentUncaptionedFileUsesOnlyTheFileCardTimestampAndStatus() {
        val timestampText = renderFileMessage(fileTimelineMessage(mine = true))
        composeRule
            .onAllNodesWithText(timestampText, useUnmergedTree = true)
            .assertCountEquals(1)
        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.sent), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    /** Opens the production menu via secondary input and records the focused message and actions. */
    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @OptIn(ExperimentalRoborazziApi::class)
    fun secondaryClickOpensActionsForTheClickedMessageOnly() {
        val appState = appState()
        val controller = ConversationController(appState = appState, initialGroup = group())
        val first = timelineMessage(body = "How about a walk later?")
        val second = timelineMessage(1, body = "See you at the park!")
        var openFor by mutableStateOf<String?>(null)
        var selectionMode by mutableStateOf(false)
        val menuOpens = mutableListOf<String>()
        composeRule.setThemed(darkTheme = true, amoled = true) {
            Surface(Modifier.fillMaxSize()) {
                Column {
                    listOf(first, second).forEach { item ->
                        Box(Modifier.testTag(item.id)) {
                            MsgMediaBubble(
                                item = item,
                                controller = controller,
                                appState = appState,
                                selectionMode = selectionMode,
                                isActionMenuOpen = openFor == item.id,
                                onActionMenuOpenChange = { open ->
                                    if (open) {
                                        openFor = item.id
                                        menuOpens += item.id
                                    } else if (openFor == item.id) {
                                        openFor = null
                                    }
                                },
                            ).Content()
                        }
                    }
                }
            }
        }

        val target = composeRule.onNodeWithTag(second.id)
        target.performMouseInput { click() }
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
        target.performMouseInput { rightClick() }
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
        composeRule
            .onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG)
            .captureRoboImage("src/test/snapshots/message_secondary_click_actions_amoled.png")
        composeRule.runOnIdle {
            assertEquals(listOf(second.id), menuOpens)
            openFor = null
            selectionMode = true
        }
        target.performMouseInput { rightClick() }
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(listOf(second.id), menuOpens) }
    }

    @Test
    fun stationaryLongPressOpensActionsAtThresholdBeforePointerUp() {
        val appState = appState()
        val controller = ConversationController(appState = appState, initialGroup = group())
        val item = timelineMessage()
        var bubbleVisible by mutableStateOf(true)
        var actionMenuOpen by mutableStateOf(false)
        var actionOpens = 0
        composeRule.setThemed {
            if (bubbleVisible) {
                Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOLD_HOST_TAG)) {
                    MsgMediaBubble(
                        item = item,
                        controller = controller,
                        appState = appState,
                        isActionMenuOpen = actionMenuOpen,
                        onActionMenuOpenChange = { open ->
                            if (open && !actionMenuOpen) actionOpens++
                            actionMenuOpen = open
                        },
                    ).Content()
                }
            }
        }
        val messageBubble = composeRule.onNodeWithTag(MESSAGE_HOLD_HOST_TAG)
        messageBubble.performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(center)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
        composeRule.runOnIdle {
            assertTrue(actionMenuOpen)
            assertEquals(1, actionOpens)
        }
        messageBubble.performTouchInput { up() }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertTrue(actionMenuOpen)
            assertEquals(1, actionOpens)
        }
        composeRule.runOnIdle { bubbleVisible = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(false, actionMenuOpen) }
    }

    @Test
    @Suppress("LongMethod") // The real MessageBubble host requires its full interaction contract.
    fun longPressDragDismissesThresholdActionsAndEntersRange() {
        val appState = appState()
        val controller = ConversationController(appState = appState, initialGroup = group())
        val item = timelineMessage()
        var selectionMode by mutableStateOf(false)
        var rangeDragActive by mutableStateOf(false)
        var actionMenuOpen by mutableStateOf(false)
        var actionOpens = 0
        var dragStarts = 0
        var dragMoves = 0
        var dragEnds = 0
        composeRule.setThemed {
            Box(Modifier.fillMaxWidth().testTag(MESSAGE_DRAG_HOST_TAG)) {
                MsgMediaBubble(
                    item = item,
                    controller = controller,
                    appState = appState,
                    selectionMode = selectionMode,
                    selected = selectionMode,
                    rangeDragActive = rangeDragActive,
                    onDragSelectionStart = {
                        rangeDragActive = true
                        selectionMode = true
                        dragStarts++
                    },
                    onDragSelection = {
                        dragMoves++
                        true
                    },
                    onDragSelectionEnd = {
                        rangeDragActive = false
                        dragEnds++
                    },
                    onDragSelectionCancel = { rangeDragActive = false },
                    isActionMenuOpen = actionMenuOpen,
                    onActionMenuOpenChange = { open ->
                        if (open && !actionMenuOpen) actionOpens++
                        actionMenuOpen = open
                    },
                ).Content()
            }
        }
        val messageBubble = composeRule.onNodeWithTag(MESSAGE_DRAG_HOST_TAG)
        messageBubble.performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(center.x, center.y + viewConfiguration.touchSlop + 24f))
        }
        composeRule.waitForIdle()

        // The first range update enters selection mode and rewrites the row's
        // visual/input chrome. The same physical pointer must remain owned by
        // the range detector across that recomposition.
        messageBubble.performTouchInput {
            moveTo(Offset(center.x, center.y + viewConfiguration.touchSlop + 48f))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, actionOpens)
        assertEquals(false, actionMenuOpen)
        assertEquals(1, dragStarts)
        assertTrue(dragMoves >= 2)
        assertEquals(1, dragEnds)
    }

    @Test
    fun longPressDragSelectsFourMessageRowsWithoutLifting() {
        assertFourRowHeldRange(mine = false, upward = false)
    }

    @Test
    fun ownRowsKeepADownwardHeldRangeWithoutLifting() {
        assertFourRowHeldRange(mine = true, upward = false)
    }

    @Test
    fun ownRowsKeepAnUpwardHeldRangeWithoutLifting() {
        assertFourRowHeldRange(mine = true, upward = true)
    }

    @Test
    fun speakableReceivedRowsKeepAHeldRangeWithoutLifting() {
        assertFourRowHeldRange(mine = false, upward = true, usableTts = true)
    }

    /**
     * Holds one of four real rows, drags across a neighbour and then the far end without lifting.
     * The range must survive the recomposition that turns on selection chrome, which is when the
     * row's optional gesture modifiers used to drop out and cancel the hold (#3407 follow-up).
     */
    @Suppress("LongMethod") // Exercises four real MessageBubble rows through their public gesture contract.
    private fun assertFourRowHeldRange(
        mine: Boolean,
        upward: Boolean,
        usableTts: Boolean = false,
    ) {
        val appState = appState()
        if (usableTts) appState.forceUsableTtsResolutionForTests()
        val controller = ConversationController(appState = appState, initialGroup = group())
        val items = List(4) { index -> timelineMessage(index, mine) }
        val rowBounds = arrayOfNulls<Rect>(items.size)
        var selectedIds by mutableStateOf(emptySet<String>())
        var anchorIndex by mutableIntStateOf(-1)
        var openedIndex by mutableIntStateOf(-1)
        var actionOpens = 0
        var dragEnds = 0
        var dragCancels = 0

        composeRule.setThemed {
            Column(Modifier.testTag(MESSAGE_RANGE_HOST_TAG)) {
                items.forEachIndexed { index, item ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .testTag("message-range-row-$index")
                            .onGloballyPositioned { rowBounds[index] = it.boundsInWindow() },
                    ) {
                        MsgMediaBubble(
                            item = item,
                            controller = controller,
                            appState = appState,
                            selectionMode = selectedIds.isNotEmpty(),
                            selected = item.record.messageIdHex in selectedIds,
                            rangeDragActive = anchorIndex == index,
                            onDragSelectionStart = { anchorIndex = index },
                            onDragSelection = { pointerWindowY ->
                                val endpoint =
                                    rowBounds.indices.minByOrNull { candidate ->
                                        abs(pointerWindowY - (rowBounds[candidate]?.center?.y ?: Float.MAX_VALUE))
                                    }
                                if (endpoint == null || anchorIndex < 0) {
                                    false
                                } else {
                                    selectedIds =
                                        (minOf(anchorIndex, endpoint)..maxOf(anchorIndex, endpoint))
                                            .mapTo(linkedSetOf()) { items[it].record.messageIdHex }
                                    true
                                }
                            },
                            onDragSelectionEnd = {
                                dragEnds++
                                anchorIndex = -1
                            },
                            onDragSelectionCancel = {
                                dragCancels++
                                anchorIndex = -1
                                selectedIds = emptySet()
                            },
                            isActionMenuOpen = openedIndex == index,
                            onActionMenuOpenChange = { open ->
                                if (open) actionOpens++
                                openedIndex = if (open) index else -1
                            },
                        ).Content()
                    }
                }
            }
        }

        fun rowCenter(index: Int) =
            composeRule
                .onNodeWithTag("message-range-row-$index")
                .fetchSemanticsNode()
                .boundsInRoot.center
        val order = if (upward) listOf(3, 2, 0) else listOf(0, 1, 3)
        val start = rowCenter(order[0])
        val neighbour = rowCenter(order[1])
        val farEnd = rowCenter(order[2])
        val root = composeRule.onNodeWithTag(MESSAGE_RANGE_HOST_TAG)
        root.performTouchInput {
            down(start)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            move()
        }
        composeRule.runOnIdle {
            assertEquals(1, actionOpens)
            assertEquals(order[0], openedIndex)
        }
        root.performTouchInput {
            moveTo(neighbour)
        }
        composeRule.runOnIdle {
            assertEquals(2, selectedIds.size)
            assertEquals(-1, openedIndex)
        }
        root.performTouchInput {
            updatePointerTo(0, farEnd)
            move(100)
            up()
        }
        composeRule.runOnIdle {
            assertEquals(4, selectedIds.size)
            assertEquals(1, dragEnds)
            assertEquals(0, dragCancels)
        }
    }

    private fun appState() = conversationAppState(ACCOUNT_REF, ACCOUNT_ID)

    private fun renderFileMessage(item: TimelineMessage): String {
        val appState = appState()
        val controller = ConversationController(appState = appState, initialGroup = group())
        var timestampText = ""
        composeRule.setThemed {
            timestampText = rememberedMessageBubbleTime(item.record.recordedAt)
            MsgMediaBubble(item = item, controller = controller, appState = appState).Content()
        }
        composeRule.runOnIdle { assertTrue(timestampText.isNotBlank()) }
        return timestampText
    }

    /** A plain text row, received by default or sent by the active account when [mine]. */
    private fun timelineMessage(
        index: Int = 0,
        mine: Boolean = false,
        body: String = "$MESSAGE_BODY $index",
    ): TimelineMessage {
        val messageId = (5 + index).toString(16).padStart(2, '0') + "00".repeat(31)
        return TimelineMessage(
            id = "msg:$messageId",
            record =
                appMessageRecord(
                    messageIdHex = messageId,
                    direction = if (mine) "sent" else "received",
                    groupIdHex = GROUP_ID,
                    sender = if (mine) ACCOUNT_ID else SENDER_ID,
                    plaintext = body,
                ),
            status = if (mine) MessageStatus.Sent else MessageStatus.Received,
        )
    }

    private fun fileTimelineMessage(mine: Boolean): TimelineMessage {
        val record =
            timelineMessage().record.copy(
                direction = if (mine) "sent" else "received",
                sender = if (mine) ACCOUNT_ID else SENDER_ID,
                plaintext = "",
                sourceEpoch = 1uL,
            )
        val media = releaseNotesAttachment()
        val projected =
            StateRecords.timelineRecord(
                messageIdHex = record.messageIdHex,
                sourceMessageIdHex = record.messageIdHex,
                direction = record.direction,
                groupIdHex = record.groupIdHex,
                sender = record.sender,
                plaintext = record.plaintext,
                contentTokens = record.contentTokens,
                kind = record.kind,
                tags = record.tags,
                timelineAt = record.recordedAt,
                receivedAt = record.receivedAt,
                media = MessageAttachments.acceptedOutcomes(listOf(media)),
                reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
                sourceEpoch = record.sourceEpoch,
            )
        return TimelineMessage(
            id = "msg:${record.messageIdHex}",
            record = record,
            status = if (mine) MessageStatus.Sent else MessageStatus.Received,
            projected = projected,
        )
    }

    private fun releaseNotesAttachment() =
        attachmentReference(
            locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/release-notes.pdf")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = "release-notes.pdf",
            mediaType = "application/pdf",
        )

    private fun group() = msgMediaGroup(GROUP_ID, "Gesture group", listOf(ACCOUNT_ID))

    private companion object {
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val SENDER_ID = "02" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
        const val MESSAGE_BODY = "Message drag host"
        const val MESSAGE_HOLD_HOST_TAG = "message-hold-host"
        const val MESSAGE_DRAG_HOST_TAG = "message-drag-host"
        const val MESSAGE_RANGE_HOST_TAG = "message-range-host"
    }
}
