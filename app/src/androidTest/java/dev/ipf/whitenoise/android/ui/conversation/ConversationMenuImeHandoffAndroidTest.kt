package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_MENU_TEST_TAG
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The message menu hides the real keyboard while it is open and hands it back to the composer when it closes. The
 * menu's open state and its blurred backdrop are read outside the conversation's root scope, so this runs the real
 * conversation against the device's input method and renderer. It runs on a physical device: the hosted API 34
 * emulator intermittently stops responding while the keyboard returns, with or without this change.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationMenuImeHandoffAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<BackOptInFixtureActivity>()

    /**
     * Uses the app's resized edge-to-edge window and its Back callback opt-in. Without them, older Android versions
     * never deliver the keyboard inset to Compose or Back to the menu's callback.
     */
    @Before
    @Suppress("DEPRECATION")
    fun configureWindow() {
        composeRule.runOnUiThread {
            composeRule.activity.enableEdgeToEdge()
            composeRule.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    @Test
    fun closingTheMessageMenuReturnsTheKeyboardToTheComposer() {
        val controller = renderConversation()
        try {
            val editor = composeRule.onNode(hasSetTextAction())
            editor.performClick()
            composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { imeVisible() }

            composeRule.onNodeWithText("message-2", substring = true, useUnmergedTree = true).performTouchInput {
                longClick()
            }
            composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { menuNodes() == 1 && !imeVisible() }
            composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
            settle()
            assertFalse("the keyboard stayed open behind the message menu", imeVisible())

            UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
            composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { menuNodes() == 0 }
            composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { imeVisible() }
            settle()
            assertTrue("closing the message menu did not return the keyboard", imeVisible())
            editor.assertIsFocused()

            // A second open and close takes the same path, so the restore effects re-key on every menu change.
            composeRule.onNodeWithText("message-3", substring = true, useUnmergedTree = true).performTouchInput {
                longClick()
            }
            composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { menuNodes() == 1 && !imeVisible() }
            UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
            composeRule.waitUntil(KEYBOARD_TIMEOUT_MS) { menuNodes() == 0 && imeVisible() }
            editor.assertIsFocused()
        } finally {
            composeRule.runOnUiThread { controller.onCleared() }
        }
    }

    /** A short received conversation with its composer, settled on the newest message. */
    private fun renderConversation(): ConversationController {
        val records = (1..4).map { timelineRecord(it.toString().repeat(64), it.toULong(), "message-$it") }
        val group = conversationTimelineTestGroup()
        val members = conversationTimelineMemberSnapshot()
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = members,
                startOnConstruction = false,
            )
        composeRule.runOnUiThread {
            runBlocking {
                controller.applyTimelinePage(
                    page = timelinePage(*records.toTypedArray()),
                    replaceWindow = true,
                    updatePagination = true,
                )
            }
            controller.markAuthoritativeTimelinePublishedForTest()
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationScreen(
                    appState = appState,
                    chat = ChatListItem(group, null, null, 1, memberSnapshot = members),
                    controller = controller,
                    onBack = {},
                    surfaceState = ConversationSurfaceState(),
                    restoredScrollSnapshot =
                        ConversationScrollSnapshot(
                            firstVisibleItemIndex = 0,
                            firstVisibleItemScrollOffset = 0,
                            anchorItemId = "msg:${records.last().messageIdHex}",
                            anchorMessageIdHex = records.last().messageIdHex,
                        ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertIsDisplayed()
        return controller
    }

    private fun menuNodes(): Int {
        val menus = composeRule.onAllNodesWithTag(MESSAGE_ACTION_MENU_TEST_TAG, useUnmergedTree = true)
        return menus.fetchSemanticsNodes().size
    }

    /** Lets a focus change, and the keyboard hiding it would trigger, reach the window before asserting. */
    private fun settle() {
        SystemClock.sleep(SETTLE_MS)
        composeRule.waitForIdle()
    }

    /** Whether the activity window's insets report the input method as visible. */
    private fun imeVisible(): Boolean =
        composeRule.runOnUiThread {
            checkNotNull(ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView))
                .isVisible(WindowInsetsCompat.Type.ime())
        }

    private companion object {
        const val KEYBOARD_TIMEOUT_MS = 10_000L
        const val SETTLE_MS = 500L
    }
}
