package dev.ipf.whitenoise.android.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_HEAD_INPUT_GATE_MILLIS
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS
import dev.ipf.whitenoise.android.ui.common.ProvideWindowLayout
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShell
import dev.ipf.whitenoise.android.ui.navigation.TWO_PANE_LIST_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the production shell with a phone window that crosses the split threshold when rotated. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ChatPaneRotationAndroidTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun selectedChatAndDraftSurviveRotationAndLandscapeKeyboard() {
        val activity = composeRule.activity
        val originalOrientation = composeRule.runOnUiThread { activity.requestedOrientation }
        configureWindow()
        try {
            rotate(landscape = false)
            openFixtureChat()
            val editor = composeRule.onNode(hasSetTextAction())
            editor.performClick().performTextInput(DRAFT)
            awaitKeyboard(visible = true)
            hideKeyboard()
            assertConversation(split = false)

            rotate(landscape = true)
            composeRule.waitUntil(WINDOW_TIMEOUT_MS) { isSplit() }
            assertConversation(split = true)
            editor.performClick()
            awaitKeyboard(visible = true)
            composeRule.waitUntil(WINDOW_TIMEOUT_MS) {
                editor.fetchSemanticsNode().boundsInWindow.bottom <= keyboardTop()
            }
            editor.assertIsDisplayed().assertIsFocused()
            composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsDisplayed()
            hideKeyboard()
            assertConversation(split = true)

            rotate(landscape = false)
            composeRule.waitUntil(WINDOW_TIMEOUT_MS) { !isSplit() }
            assertConversation(split = false)
        } finally {
            composeRule.runOnUiThread { activity.requestedOrientation = originalOrientation }
        }
    }

    @Suppress("DEPRECATION")
    private fun configureWindow() {
        composeRule.runOnUiThread {
            composeRule.activity.enableEdgeToEdge()
            composeRule.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    /** Opens the production route by tapping a seeded list row; history comes from its normal timeline subscription. */
    private fun openFixtureChat() {
        val group = conversationTimelineTestGroup()
        val page = timelinePage(timelineRecord(ConversationTimelineTestIds.MESSAGE_A, 1uL, HISTORY))
        val timeline = ScriptedConversationTimelineSubscription(page)
        val subscriptions = ScriptedConversationLiveSubscriptions(listOf(timeline), group)
        val state = conversationTimelineTestAppState(subscriptions.subscriptions)
        val row =
            notificationChatListRow().copy(
                lastMessage = null,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
            )
        composeRule.setContent { WhiteNoiseTheme { ProvideWindowLayout { MainShell(appState = state) } } }
        composeRule.waitUntil(WINDOW_TIMEOUT_MS) {
            composeRule.runOnUiThread {
                val chats = state.chatsController
                chats?.boundAccountRef == state.activeAccountRef && chats?.isLoading == false
            }
        }
        composeRule.runOnIdle { checkNotNull(state.chatsController).applyChatListRow(row) }
        val title = requireNotNull(row.title)
        composeRule.waitUntil(WINDOW_TIMEOUT_MS) {
            composeRule.onAllNodes(hasText(title)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
        composeRule.onNodeWithText(title).performClick()
        composeRule.waitUntil(WINDOW_TIMEOUT_MS) {
            composeRule.onAllNodes(hasText(HISTORY), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertConversation(split: Boolean) {
        val header = hasTestTag(CONVERSATION_TOP_BAR_TAG)
        val back = hasContentDescription(composeRule.activity.getString(R.string.back))
        val backInHeader = composeRule.onNode(back and hasAnyAncestor(header), useUnmergedTree = true)
        val list = composeRule.onNodeWithTag(TWO_PANE_LIST_TAG)
        if (split) {
            list.assertIsDisplayed()
            backInHeader.assertDoesNotExist()
        } else {
            list.assertDoesNotExist()
            backInHeader.assertIsDisplayed()
        }
        composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(HISTORY, useUnmergedTree = true).assertIsDisplayed()
        val editor = composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
        assertEquals(DRAFT, editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    private fun isSplit() = composeRule.onAllNodes(hasTestTag(TWO_PANE_LIST_TAG)).fetchSemanticsNodes().isNotEmpty()

    private fun rotate(landscape: Boolean) {
        val request =
            if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val expected = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        composeRule.runOnUiThread { composeRule.activity.requestedOrientation = request }
        composeRule.waitUntil(WINDOW_TIMEOUT_MS) {
            composeRule.runOnUiThread { composeRule.activity.resources.configuration.orientation == expected }
        }
    }

    private fun hideKeyboard() {
        composeRule.runOnUiThread {
            val decor = composeRule.activity.window.decorView
            checkNotNull(ViewCompat.getWindowInsetsController(decor)).hide(WindowInsetsCompat.Type.ime())
        }
        awaitKeyboard(visible = false)
    }

    private fun awaitKeyboard(visible: Boolean) {
        composeRule.waitUntil(WINDOW_TIMEOUT_MS) {
            composeRule.runOnUiThread {
                val ime = WindowInsetsCompat.Type.ime()
                val insets =
                    ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView) ?: return@runOnUiThread false
                insets.isVisible(ime) == visible && (insets.getInsets(ime).bottom > 0) == visible
            }
        }
    }

    private fun keyboardTop(): Int =
        composeRule.runOnUiThread {
            val activity = composeRule.activity
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
            activity.windowManager.currentWindowMetrics.bounds.bottom -
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        }

    private companion object {
        const val DRAFT = "Unsent layout draft"
        const val HISTORY = "Existing conversation message"
        const val WINDOW_TIMEOUT_MS = 10_000L
    }
}
