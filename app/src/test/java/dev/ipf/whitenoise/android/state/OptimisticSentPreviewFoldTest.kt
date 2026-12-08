package dev.ipf.whitenoise.android.state

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi.NOT_APPLICABLE
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.applyPinState
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.applySubscriptionChatListRow
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.backingRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.controllerWithRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.preview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.replaceRows
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.row
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.singlePreview
import dev.ipf.whitenoise.android.state.OptimisticSentPreviewFixtures.withLast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en")
class OptimisticSentPreviewReturnFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun firstComposedListFrameAfterConversationDisposalUsesOptimisticFinalIndex() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        val firstFrameOrder = mutableListOf<String>()
        var conversationVisible by mutableStateOf(true)
        composeRule.setContent {
            val listVisible = !conversationVisible
            LaunchedEffect(controller, listVisible) {
                controller.setChatListVisible(listVisible)
            }
            if (listVisible) {
                val visibleIds = controller.items.map { it.id }
                Column(
                    Modifier.onGloballyPositioned {
                        if (firstFrameOrder.isEmpty()) firstFrameOrder += visibleIds
                    },
                ) {
                    visibleIds.forEach { BasicText(it) }
                }
            }
        }
        composeRule.runOnIdle {
            controller.setChatListVisible(false)
            controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
            // MainShell flushes the hidden controller before disposing the route.
            controller.setChatListVisible(true)
            conversationVisible = false
        }
        composeRule.waitForIdle()
        assertEquals(listOf("chat-b", "chat-a"), firstFrameOrder)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class OptimisticSentPreviewAuthoritativeFoldTest {
    @Test
    fun distinctSameSecondActivitySupersedesAnUnresolvedOptimisticPreview() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 20uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).copy(
                lastMessage =
                    preview("0a-incoming-b", "same-second incoming", 20uL, NOT_APPLICABLE),
                unreadCount = 1uL,
                hasUnread = true,
                firstUnreadMessageIdHex = "0a-incoming-b",
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "ff-sent-b")
        controller.setChatListVisible(true)
        val projection = controller.items.single().projection
        assertEquals("0a-incoming-b", projection?.lastMessage?.messageIdHex)
        assertEquals("same-second incoming", projection?.lastMessage?.plaintext)
        assertEquals(1uL, projection?.unreadCount)
        assertEquals(true, projection?.hasUnread)
        assertEquals("0a-incoming-b", projection?.firstUnreadMessageIdHex)
    }

    @Test
    fun backwardSameSecondSubscriptionRowUpdatesContentWithoutLoweringOrder() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "sent B", 20uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "ff-sent-b")
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).withLast("ff-sent-b", "sent B", NOT_APPLICABLE),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Renamed", 20uL).copy(
                lastMessage =
                    preview("0a-reply-b", "same-second reply", 20uL, NOT_APPLICABLE),
                muted = true,
            ),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        val projection = controller.items.first().projection
        assertEquals("0a-reply-b", projection?.lastMessage?.messageIdHex)
        assertEquals("same-second reply", projection?.lastMessage?.plaintext)
        assertEquals("Renamed", projection?.groupName)
        assertTrue(projection?.muted == true)
    }

    @Test
    fun lateConfirmedEchoCannotReplaceBackwardAcceptedAuthoritativeContent() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "sent B", 20uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-b", "ff-sent-b")
        val sentRow = row("chat-b", "Zulu", 20uL).withLast("ff-sent-b", "sent B", NOT_APPLICABLE)
        applySubscriptionChatListRow(controller, sentRow, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        applySubscriptionChatListRow(
            controller,
            row("chat-b", "Zulu", 20uL).withLast("0a-reply-b", "same-second reply", NOT_APPLICABLE),
            ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        )
        applySubscriptionChatListRow(controller, sentRow, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        controller.setChatListVisible(true)
        val projection = controller.items.single().projection
        assertEquals("0a-reply-b", projection?.lastMessage?.messageIdHex)
        assertEquals("same-second reply", projection?.lastMessage?.plaintext)
    }

    @Test
    fun clockSkewedOptimisticSendUpdatesPreviewWithoutLoweringRecency() {
        val controller = controllerWithRows(row("chat-b", "Beta", 30uL))
        controller.setChatListVisible(false)
        val applied = controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "local pending", 20uL))
        controller.setChatListVisible(true)
        assertTrue(applied)
        val current = controller.items.single().projection
        assertEquals("temp-b", current?.lastMessage?.messageIdHex)
        assertEquals("local pending", current?.lastMessage?.plaintext)
        assertEquals(30uL, current?.activitySortAt)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class OptimisticSentPreviewPendingRetirementTest {
    @Test
    fun pendingSendRetiredByNewerEchoStillOwnsItsLateEchoAfterCommit() {
        val controller = controllerWithRows(row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-1", "pending 1", 20uL))
        controller.applyOptimisticSentPreview("chat-b", preview("temp-2", "pending 2", 20uL))
        controller.commitOptimisticSentPreview("chat-b", "temp-2", "confirmed-a")
        replaceRows(
            controller,
            listOf(row("chat-b", "Zulu", 20uL).withLast("confirmed-a", "pending 2", NOT_APPLICABLE)),
        )
        controller.commitOptimisticSentPreview("chat-b", "temp-1", "confirmed-z")
        controller.applyChatListRow(row("chat-b", "Zulu", 20uL).withLast("confirmed-z", "pending 1", NOT_APPLICABLE))
        controller.setChatListVisible(true)
        assertEquals("confirmed-a", controller.singlePreview()?.messageIdHex)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class OptimisticSentPreviewMetadataTest {
    @Test
    fun matchingAuthoritativePinRedeliveryDoesNotRefoldBackingRows() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        applyPinState(controller, listOf("chat-b"))
        val normalizedRows = backingRows(controller)
        applyPinState(controller, listOf("chat-b"))
        val redeliveredRows = backingRows(controller)
        assertEquals(normalizedRows.keys, redeliveredRows.keys)
        normalizedRows.forEach { (groupId, normalizedRow) ->
            assertSame(normalizedRow, redeliveredRows.getValue(groupId))
        }
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
    }

    @Test
    fun pinUpdateDuringPendingSendSurvivesRollback() {
        val controller = controllerWithRows(row("chat-a", "Alpha", 20uL), row("chat-b", "Zulu", 10uL))
        controller.setChatListVisible(false)
        controller.applyOptimisticSentPreview("chat-b", preview("temp-b", "pending B", 20uL))
        applyPinState(controller, listOf("chat-b"))
        controller.rollbackOptimisticSentPreview("chat-b", "temp-b")
        controller.setChatListVisible(true)
        assertEquals(listOf("chat-b", "chat-a"), controller.items.map { it.id })
        val projection = controller.items.first().projection
        assertTrue(projection?.pinned == true)
        assertEquals(0u, projection?.pinnedPosition)
    }
}

/** Android-side projection contract for the MDK local-delete frontier in #1646. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class LocalDeletedGroupProjectionTest {
    /** A restart keeps a locally deleted group absent until MDK publishes a newer authoritative row. */
    @Test
    fun restartSnapshotKeepsDeletedGroupAbsentUntilMdkRepublishesThatRow() {
        val deleted = row("deleted-group", "Deleted", 10uL)
        val untouched = row("untouched-group", "Untouched", 20uL)
        controllerWithRows(deleted, untouched).onCleared()

        // A fresh controller has no deletion cache; MDK's post-restart snapshot omits the row.
        val restarted = controllerWithRows(untouched)
        assertEquals(listOf("untouched-group"), restarted.items.map { it.id })

        // A newer delivery republishes only its group's row without reviving other absent groups.
        restarted.setChatListVisible(false)
        restarted.applyChatListRow(deleted.copy(activitySortAt = 30uL, updatedAt = 30uL))
        restarted.setChatListVisible(true)
        assertEquals(listOf("deleted-group", "untouched-group"), restarted.items.map { it.id })
        restarted.onCleared()
    }
}
