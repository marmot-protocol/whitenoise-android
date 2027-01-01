package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelinePublishMode
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.hexId
import dev.ipf.whitenoise.android.state.hydratedRecord
import dev.ipf.whitenoise.android.state.lostReplyTarget
import dev.ipf.whitenoise.android.state.publishTimelineFromIndexes
import dev.ipf.whitenoise.android.state.removeDepartedRows
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The open conversation while the message that its reply answers leaves the chat. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DepartedReplyTargetScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val rows = (1..4).map { hydratedRecord(hexId(it), (it * 10).toULong(), "row $it") }
    private var controller: ConversationController? = null

    /** Ends the conversation's jobs. */
    @After
    fun closeConversation() {
        controller?.onCleared()
    }

    /** The removal stays known, yet later changes of other rows are still published in place, also after the reply. */
    @Test
    fun otherRowsStillUpdateInPlaceAfterTheReplysMessageIsGone() {
        val conversation = mountScreen()
        val target = rows[1].messageIdHex
        composeRule.runOnIdle {
            conversation.replyingTo = timelineAppMessage(target)
            conversation.removeDepartedRows(setOf(target))
            conversation.publishTimelineFromIndexes()
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals(emptySet<String>(), conversation.pendingTimelineRemovedMessageIds)
            assertTrue(conversation.lostReplyTarget(target))
        }
        // The first page without the message closes the gap in the row order, which is a full publication.
        applyNewestRow(conversation, "row 4")
        assertUpdatesInPlace(conversation, "changed")
        composeRule.runOnIdle { conversation.replyingTo = null }
        composeRule.waitForIdle()
        assertUpdatesInPlace(conversation, "changed again")
        composeRule.runOnIdle { assertFalse(conversation.lostReplyTarget(rows[0].messageIdHex)) }
    }

    /** Applies a page that changes only the newest row to [text] and expects the cheap publication. */
    private fun assertUpdatesInPlace(
        conversation: ConversationController,
        text: String,
    ) {
        applyNewestRow(conversation, text)
        composeRule.runOnIdle {
            assertEquals(TimelinePublishMode.ROWS_REPLACED_IN_PLACE, conversation.lastTimelinePublishMode)
        }
    }

    /** Applies the page after the removal, with [text] in its newest row. */
    private fun applyNewestRow(
        conversation: ConversationController,
        text: String,
    ) {
        val page = listOf(rows[0], rows[2], hydratedRecord(rows[3].messageIdHex, 40uL, text))
        composeRule.runOnIdle {
            runBlocking {
                conversation.applyTimelinePage(TimelinePageFfi(page, false, false), false, updatePagination = true)
            }
        }
        composeRule.waitForIdle()
    }

    /** Mounts the production screen over a loaded conversation with [rows]. */
    private fun mountScreen(): ConversationController {
        val group = conversationTimelineTestGroup()
        val page = TimelinePageFfi(rows, hasMoreBefore = false, hasMoreAfter = false)
        val scripts = listOf(ScriptedConversationTimelineSubscription(snapshotPage = page))
        val live = ScriptedConversationLiveSubscriptions(timelineScripts = scripts, group = group)
        val conversation =
            ConversationController(
                appState = conversationTimelineTestAppState(live.subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        controller = conversation
        awaitConversationCondition { conversation.timeline.size == rows.size }
        val chat =
            ChatListItem(
                group = group,
                latest = null,
                otherMemberAccount = null,
                memberCount = 1,
                memberSnapshot = conversationTimelineMemberSnapshot(),
                projection = chatRow(group.groupIdHex).copy(unreadCount = 0uL, hasUnread = false),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationScreen(conversation.appState, chat, controller = conversation, onBack = {})
            }
        }
        composeRule.waitForIdle()
        return conversation
    }
}
