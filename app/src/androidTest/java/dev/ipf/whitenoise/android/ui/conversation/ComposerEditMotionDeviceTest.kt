package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDIT_CANCEL_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Clockless real-device verification of message-edit flight: long-pressing an outgoing message
 * and tapping Edit glides the message bubble and text into the composer with the keyboard
 * initially closed and with it open before the message menu.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ComposerEditMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    @Test
    fun editMessageGlidesBubbleAndTextIntoComposerSmoothly() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val controller = renderConversation()
        try {
            val multiline =
                checkNotNull(device.wait(Until.findObject(By.textContains("glides cleanly into")), TIMEOUT_MS))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            longPress(device, multiline.visibleBounds)
            val edit = checkNotNull(device.wait(Until.findObject(By.text("Edit")), TIMEOUT_MS))
            SystemClock.sleep(MENU_HOLD_MS)

            edit.click()
            SystemClock.sleep(FLIGHT_OBSERVATION_MS)
            val cancelEdit =
                checkNotNull(device.wait(Until.findObject(By.res(COMPOSER_EDIT_CANCEL_TAG)), TIMEOUT_MS))
            assertTrue("keyboard should open alongside edit handoff", waitForIme(visible = true))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            cancelEdit.click()
            assertTrue(device.wait(Until.gone(By.res(COMPOSER_EDIT_CANCEL_TAG)), TIMEOUT_MS))
            device.pressBack()
            assertTrue("Back should dismiss keyboard after cancel", waitForIme(visible = false))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            editWithKeyboardInitiallyOpen(device)
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

    /** Exercises the menu's keyboard hold with an unsent draft and then cancels the edit. */
    private fun editWithKeyboardInitiallyOpen(device: UiDevice) {
        val editor = checkNotNull(device.wait(Until.findObject(By.clazz("android.widget.EditText")), TIMEOUT_MS))
        editor.click()
        assertTrue("keyboard should open before the second message menu", waitForIme(visible = true))
        editor.text = "Unsent draft"
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        val shortMsg =
            checkNotNull(device.wait(Until.findObject(By.textContains("Quick update ready")), TIMEOUT_MS))
        longPress(device, shortMsg.visibleBounds)
        val secondEdit = checkNotNull(device.wait(Until.findObject(By.text("Edit")), TIMEOUT_MS))
        assertTrue("the message menu should hide the warm keyboard", waitForIme(visible = false))
        SystemClock.sleep(MENU_HOLD_MS)

        secondEdit.click()
        SystemClock.sleep(FLIGHT_OBSERVATION_MS)
        assertNotNull(device.wait(Until.findObject(By.res(COMPOSER_EDIT_CANCEL_TAG)), TIMEOUT_MS))
        assertTrue("keyboard should return on the second edit handoff", waitForIme(visible = true))
        assertEditText(device, "Quick update ready to refine in the composer.")
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        checkNotNull(device.findObject(By.res(COMPOSER_EDIT_CANCEL_TAG))).click()
        assertTrue(device.wait(Until.gone(By.res(COMPOSER_EDIT_CANCEL_TAG)), TIMEOUT_MS))
        assertEditText(device, "Unsent draft")
    }

    /** Checks the live editor once the traveling text has handed off. */
    private fun assertEditText(
        device: UiDevice,
        expected: String,
    ) {
        val editor = By.clazz("android.widget.EditText").text(expected)
        assertNotNull("Expected composer text: $expected", device.wait(Until.findObject(editor), TIMEOUT_MS))
    }

    private fun longPress(
        device: UiDevice,
        bounds: android.graphics.Rect,
    ) {
        device.swipe(bounds.centerX(), bounds.centerY(), bounds.centerX(), bounds.centerY(), LONG_PRESS_STEPS)
    }

    private fun waitForIme(visible: Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            var current = !visible
            scenario.scenario.onActivity { activity ->
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                current = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            if (current == visible) return true
            SystemClock.sleep(50L)
        }
        return false
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Suppress("DEPRECATION")
    private fun renderConversation(): ConversationController {
        val records = fixtureRecords()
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
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            runBlocking {
                controller.applyTimelinePage(
                    page = timelinePage(*records.toTypedArray()),
                    replaceWindow = true,
                    updatePagination = true,
                )
            }
            controller.markAuthoritativeTimelinePublishedForTest()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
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
            }
        }
        return controller
    }

    private fun fixtureRecords() =
        listOf(
            timelineRecord("1".repeat(64), 100uL, "Hey! Ready to check the message edit transition."),
            timelineRecord(
                "2".repeat(64),
                200uL,
                "When you tap Edit on a multi-line message, the bubble and text " +
                    "glides cleanly into the rising composer as one smooth motion.",
            ).copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID),
            timelineRecord(
                "3".repeat(64),
                300uL,
                "Quick update ready to refine in the composer.",
            ).copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID),
        )

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val LONG_PRESS_STEPS = 45
        const val MENU_HOLD_MS = 550L
        const val FLIGHT_OBSERVATION_MS = 650L
        const val INSPECTION_PAUSE_MS = 900L
    }
}
