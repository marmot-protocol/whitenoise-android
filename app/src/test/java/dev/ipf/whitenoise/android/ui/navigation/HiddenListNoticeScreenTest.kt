package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.LockableHiddenMessageStore
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_INITIAL_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * A chat whose "Delete for me" list can never open again says so instead of loading or claiming to be empty, and the
 * person can clear the list from there (#5909). Runs the production screen over the real encrypted store.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class HiddenListNoticeScreenTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = LockableHiddenMessageStore(keySeed = 61)

    /** Installs the lockable key and starts from an empty hidden-message store. */
    @Before
    fun installLockableKey() = store.install()

    /** Removes the sealed payload and restores the shared test keys. */
    @After
    fun restoreKeys() = store.restore()

    /** The notice replaces both the loader and the empty state, and older history is not paged through meanwhile. */
    @Test
    fun lostListIsExplainedAndCancelKeepsEverythingWithheld() =
        withLostList { timeline ->
            composeRule.onNodeWithText(text(R.string.hidden_list_unreadable)).assertIsDisplayed()
            composeRule.onNodeWithText(text(R.string.no_messages_yet)).assertDoesNotExist()
            composeRule.onNodeWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertDoesNotExist()
            assertEquals("a withheld chat pages nothing", 0, timeline.backwardsCallCount)
            composeRule.onNode(isRoot()).captureRoboImage("src/test/snapshots/hidden_list_unreadable_chat.png")

            composeRule.onNodeWithTag(DETAILS).performClick()
            composeRule.onNodeWithText(text(R.string.hidden_list_clear_body)).assertIsDisplayed()
            composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/hidden_list_clear_dialog.png")
            composeRule.onNodeWithTag("confirmation.cancel").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithText(text(R.string.hidden_list_clear_body)).assertDoesNotExist()
            composeRule.onNodeWithTag(NOTICE).assertIsDisplayed()
            assertNotNull(store.payload())
        }

    /** Confirming clears the list, withdraws the notice and shows the chat's newest messages, hidden ones included. */
    @Test
    fun clearingTheListShowsTheNewestMessagesAgain() =
        withLostList {
            composeRule.onNodeWithTag(DETAILS).performClick()
            composeRule.onNodeWithTag("confirmation.confirm").performClick()
            awaitCondition { store.payload() == null && !isShown(NOTICE) && isShown(rowTag(HIDDEN)) }

            composeRule.onNodeWithTag(rowTag(VISIBLE), useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithTag(rowTag(HIDDEN), useUnmergedTree = true).assertIsDisplayed()
            assertNull(store.payload())
        }

    /** Opens a chat with older history whose hide list was sealed with a key that no longer exists. */
    private fun withLostList(block: (ScriptedConversationTimelineSubscription) -> Unit) {
        store.seal(ConversationTimelineTestIds.ACCOUNT_REF, ConversationTimelineTestIds.GROUP_ID, setOf(HIDDEN))
        store.keyLost.set(true)
        val page = timelinePage(timelineRecord(VISIBLE, 10uL, "still here"), timelineRecord(HIDDEN, 20uL, "deleted"))
        val timeline = ScriptedConversationTimelineSubscription(page.copy(hasMoreBefore = true), backwardsPage = page)
        val scripted = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
        val harness = DirectNotificationConversationHarness(composeRule)
        val fixture = harness.create(scripted.subscriptions)
        val mounted = mutableStateOf(true)
        try {
            fixture.appState.attachConversationController(fixture.controller)
            harness.mount(fixture, mounted, notificationOpenRequestId = { 0L })
            awaitCondition { isShown(NOTICE) }
            composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
            block(timeline)
        } finally {
            try {
                harness.dispose(fixture, mounted)
            } finally {
                awaitOpenedTimelineSubscriptionsClosed(scripted)
            }
        }
    }

    /** Whether a node with [tag] is in the tree. */
    private fun isShown(tag: String) = composeRule.onAllNodesWithTag(tag, true).fetchSemanticsNodes().isNotEmpty()

    /** Advances the looper and the frame clock until [condition] holds, bounded in real time. */
    private fun awaitCondition(condition: () -> Boolean) {
        awaitConversationCondition(WAIT_MILLIS) {
            ShadowLooper.idleMainLooper(STEP_MILLIS, TimeUnit.MILLISECONDS)
            composeRule.waitForIdle()
            condition()
        }
    }

    /** The English resource behind [id]. */
    private fun text(id: Int): String = context.getString(id)

    /** The test tag of one message's bubble row. */
    private fun rowTag(messageIdHex: String): String = messageBubbleRowTestTag(messageIdHex)

    private companion object {
        const val NOTICE = "conversation.hidden_list.notice"
        const val DETAILS = "conversation.hidden_list.details"
        const val WAIT_MILLIS = 20_000L
        const val STEP_MILLIS = 100L

        /** Past both loader grace periods. */
        const val SETTLE_MILLIS = 1_500L
        val VISIBLE = ConversationTimelineTestIds.MESSAGE_A
        val HIDDEN = ConversationTimelineTestIds.MESSAGE_B
    }
}
