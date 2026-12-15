package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.applyPreComposeWindowBackground
import dev.ipf.whitenoise.android.state.AppThemeMode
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
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDITOR_VIEWPORT_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDIT_CANCEL_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises edit flight with the keyboard initially closed and initially open.
 * A plain activity keeps the animations on the device's frame clock during recording.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ComposerEditMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Real chat row and conversation body, once cold and once after returning to the list. */
    @Test
    fun openAndReturnToChatTwice() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val controller = renderConversation(startOnList = true)
        try {
            scenario.scenario.traceMotionFrames("chat_open") { mark ->
                repeat(2) {
                    val row = device.awaitNode(By.res("motion-row"))
                    SystemClock.sleep(INSPECTION_PAUSE_MS)
                    mark("open$it")
                    row.click()
                    device.awaitNode(By.textContains("glides cleanly into"))
                    SystemClock.sleep(INSPECTION_PAUSE_MS)
                    mark("return$it")
                    device.pressBack()
                    assertTrue(device.wait(Until.gone(By.textContains("glides cleanly into")), TIMEOUT_MS))
                    device.awaitNode(By.res("motion-row"))
                }
                SystemClock.sleep(INSPECTION_PAUSE_MS)
            }
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

    /** Opens Edit from both keyboard states and checks that cancelling restores the unsent draft. */
    @Test
    fun editMessageGlidesBubbleAndTextIntoComposerSmoothly() = exerciseEdit(reducedMotion = false)

    /** Use the app's reduced-motion preference with the real system keyboard still animating. */
    @Test
    fun reducedMotionEditRestoresTheDraftWithBothKeyboardStates() = exerciseEdit(reducedMotion = true)

    /** Use identical pointer input and draft assertions for both animation preferences. */
    private fun exerciseEdit(reducedMotion: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val editLabel = instrumentation.targetContext.getString(R.string.edit)
        val controller = renderConversation(reducedMotion = reducedMotion)
        try {
            scenario.scenario.traceMotionFrames(if (reducedMotion) "reduced_edit" else "edit") { mark ->
                assertTrue("keyboard should start closed", waitForIme(visible = false))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                mark("menu_closed")
                val edit = device.openMessageMenu("glides cleanly into", editLabel)
                SystemClock.sleep(MENU_HOLD_MS)

                mark("edit_closed")
                edit.click()
                SystemClock.sleep(FLIGHT_OBSERVATION_MS)
                device.awaitNode(By.res(COMPOSER_EDIT_CANCEL_TAG))
                assertTrue("keyboard should open alongside edit handoff", waitForIme(visible = true))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                mark("cancel_closed")
                device.cancelEdit()
                mark("hide_ime")
                device.pressBack()
                assertTrue("Back should dismiss keyboard after cancel", waitForIme(visible = false))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                editWithKeyboardInitiallyOpen(device, editLabel, mark)
            }
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

    /** Exercises the menu's keyboard hold with an unsent draft and then cancels the edit. */
    private fun editWithKeyboardInitiallyOpen(
        device: UiDevice,
        editLabel: String,
        mark: (String) -> Unit,
    ) {
        val editor = device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG))
        mark("show_ime")
        editor.click()
        assertTrue("docked keyboard should open before the second menu", waitForIme(visible = true, docked = true))
        editor.text = "Unsent draft"
        device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text("Unsent draft"))
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        mark("menu_open")
        val edit = device.openMessageMenu("Quick update ready", editLabel)
        assertTrue("the message menu should hide the warm keyboard", waitForIme(visible = false))
        SystemClock.sleep(MENU_HOLD_MS)

        mark("edit_open")
        edit.click()
        SystemClock.sleep(FLIGHT_OBSERVATION_MS)
        device.awaitNode(By.res(COMPOSER_EDIT_CANCEL_TAG))
        assertTrue("keyboard should return on the second edit handoff", waitForIme(visible = true))
        device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text("Quick update ready to refine in the composer."))
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        mark("cancel_open")
        device.cancelEdit()
        device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text("Unsent draft"))
        SystemClock.sleep(INSPECTION_PAUSE_MS)
    }

    /** Long-presses the message on screen and waits for the localized Edit action. */
    private fun UiDevice.openMessageMenu(
        message: String,
        editLabel: String,
    ): UiObject2 {
        awaitNode(By.textContains(message)).longClick()
        return awaitNode(By.text(editLabel))
    }

    /** Waits for the accessibility tree to expose the requested node. */
    private fun UiDevice.awaitNode(selector: BySelector): UiObject2 =
        checkNotNull(wait(Until.findObject(selector), TIMEOUT_MS)) { "Expected visible node matching $selector" }

    /** Taps Cancel and waits for the edit controls to clear. */
    private fun UiDevice.cancelEdit() {
        awaitNode(By.res(COMPOSER_EDIT_CANCEL_TAG)).click()
        assertTrue("Cancel should dismiss edit mode", wait(Until.gone(By.res(COMPOSER_EDIT_CANCEL_TAG)), TIMEOUT_MS))
    }

    /** Waits for the requested IME visibility and, when [docked] is set, a positive bottom inset. */
    private fun waitForIme(
        visible: Boolean,
        docked: Boolean = false,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            var current = !visible
            scenario.scenario.onActivity { activity ->
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                val ime = WindowInsetsCompat.Type.ime()
                val imeVisible = insets?.isVisible(ime) == true
                current = imeVisible && (!docked || (insets?.getInsets(ime)?.bottom ?: 0) > 0)
            }
            if (current == visible) return true
            SystemClock.sleep(50L)
        }
        return false
    }

    /** Loads the fixture transcript in an AMOLED window on the Android frame clock. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Suppress("DEPRECATION")
    private fun renderConversation(
        startOnList: Boolean = false,
        reducedMotion: Boolean = false,
    ): ConversationController {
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
            activity.window.applyPreComposeWindowBackground(AppThemeMode.Amoled, systemDarkTheme = true)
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
                    CompositionLocalProvider(LocalSystemAnimationsEnabled provides if (reducedMotion) false else null) {
                        Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                            val chat = ChatListItem(group, null, null, 1, memberSnapshot = members)
                            RecordedChatRoute(startOnList, appState, chat) { back ->
                                ConversationScreen(
                                    appState = appState,
                                    chat = chat,
                                    controller = controller,
                                    onBack = back,
                                    surfaceState = androidx.compose.runtime.remember { ConversationSurfaceState() },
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
        const val MENU_HOLD_MS = 550L
        const val FLIGHT_OBSERVATION_MS = 650L
        const val INSPECTION_PAUSE_MS = 900L
    }
}
