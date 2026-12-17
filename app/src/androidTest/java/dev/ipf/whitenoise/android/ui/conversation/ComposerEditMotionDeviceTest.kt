package dev.ipf.whitenoise.android.ui.conversation

import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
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
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.applyPreComposeWindowBackground
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.notifiedMessagePreview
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

    /** Cross-check a recording against the actual draw clock without logging text or IDs. */
    private val samples = ArrayList<Pair<Long, ComposerEditFlightGeometry>>()

    /** Return twice, including immediately after the menu appears, and check the actual keyboard edge. */
    @Test
    fun rapidMenuBackKeepsEditorAboveKeyboard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val editLabel = instrumentation.targetContext.getString(R.string.edit)
        val controller = renderConversation()
        try {
            scenario.scenario.traceMotionFrames("menu_back") { mark ->
                device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG)).click()
                assertTrue(waitForIme(visible = true, docked = true))
                repeat(2) { pass ->
                    SystemClock.sleep(INSPECTION_PAUSE_MS)
                    mark("menu$pass")
                    device.openMessageMenu("The bookshop opens", editLabel)
                    assertTrue(waitForIme(visible = false))
                    if (pass == 0) SystemClock.sleep(MENU_HOLD_MS)
                    mark("back$pass")
                    device.pressBack()
                    assertTrue(device.wait(Until.gone(By.text(editLabel)), TIMEOUT_MS))
                    assertTrue(waitForIme(visible = true, docked = true))
                    SystemClock.sleep(INSPECTION_PAUSE_MS)
                    val editor = device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG))
                    val bounds = editor.visibleBounds
                    scenario.scenario.onActivity { activity ->
                        val view = activity.window.decorView
                        val insets = checkNotNull(ViewCompat.getRootWindowInsets(view))
                        val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                        val location = IntArray(2)
                        view.getLocationOnScreen(location)
                        val edge = location[1] + view.height - keyboard
                        assertTrue("Editor $bounds covered at $edge", !bounds.isEmpty && bounds.bottom <= edge)
                    }
                }
            }
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

    /** Serialize after the exercise to keep formatting and IPC outside all measured frames. */
    private fun reportDraws() {
        val result = Bundle()
        scenario.scenario.onActivity {
            val draws =
                samples.joinToString(",") { (time, frame) ->
                    val box = frame.bounds
                    "$time:${frame.progress}:${box.left}:${box.top}:${box.right}:${box.bottom}:${frame.scrimAlpha}"
                }
            result.putString("motion_edit_geometry", draws)
            val insets =
                samples.joinToString(",") { (time, frame) ->
                    val ime = frame.ime
                    val held = ime.heldImeBottomPx ?: -1
                    "$time:${ime.imeBottomPx}:${ime.imeTargetBottomPx}:${ime.navBottomPx}:$held:${frame.liftPx}"
                }
            result.putString("motion_edit_insets", insets)
        }
        InstrumentationRegistry.getInstrumentation().addResults(result)
    }

    /**
     * Records the saved-anchor entry, used when the list has no authoritative read projection. This traces motion
     * only; `ConversationScrollRestoreTest` covers which row and offset a saved position restores.
     */
    @Test
    fun openAndReturnToChatTwice() = exerciseChatRoute(readAtNewest = false)

    /** The normal read-at-newest path has no saved position and can reveal the seeded tail immediately. */
    @Test
    fun openReadChatAtNewestTwice() = exerciseChatRoute(readAtNewest = true)

    /** Use the same row, messages and pointer sequence for first entry and reentry in both cases. */
    private fun exerciseChatRoute(readAtNewest: Boolean) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val controller = renderConversation(startOnList = true, readAtNewest = readAtNewest)
        try {
            scenario.scenario.traceMotionFrames(if (readAtNewest) "chat_newest" else "chat_open") { mark ->
                repeat(2) {
                    val row = device.awaitNode(By.res("motion-row"))
                    SystemClock.sleep(INSPECTION_PAUSE_MS)
                    mark("open$it")
                    row.click()
                    device.awaitNode(By.textContains("Meet me at the bookshop"))
                    SystemClock.sleep(INSPECTION_PAUSE_MS)
                    mark("return$it")
                    device.pressBack()
                    assertTrue(device.wait(Until.gone(By.textContains("Meet me at the bookshop")), TIMEOUT_MS))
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

    /** Exercise a line wrap change with a held keyboard and a separate draft to restore. */
    @Test
    fun editWrappedMessageWithKeyboardInitiallyOpen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val editLabel = instrumentation.targetContext.getString(R.string.edit)
        val controller = renderConversation()
        try {
            scenario.scenario.traceMotionFrames("edit") { mark ->
                editWithKeyboardInitiallyOpen(device, editLabel, mark, WRAPPED_MESSAGE)
            }
            reportDraws()
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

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
                val edit = device.openMessageMenu("Meet me at the bookshop", editLabel)
                SystemClock.sleep(MENU_HOLD_MS)

                edit.tapAtRelease("edit_closed", mark)
                SystemClock.sleep(FLIGHT_OBSERVATION_MS)
                device.awaitNode(By.res(COMPOSER_EDIT_CANCEL_TAG))
                assertTrue("keyboard should open alongside edit handoff", waitForIme(visible = true))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                device.cancelEdit("cancel_closed", mark)
                mark("hide_ime")
                device.pressBack()
                assertTrue("Back should dismiss keyboard after cancel", waitForIme(visible = false))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                editWithKeyboardInitiallyOpen(device, editLabel, mark)
            }
            reportDraws()
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

    /** Exercises the menu's keyboard hold with an unsent draft and then cancels the edit. */
    private fun editWithKeyboardInitiallyOpen(
        device: UiDevice,
        editLabel: String,
        mark: (String) -> Unit,
        message: String = "The bookshop opens at ten.",
    ) {
        val editor = device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG))
        mark("show_ime")
        editor.click()
        assertTrue("docked keyboard should open before the second menu", waitForIme(visible = true, docked = true))
        editor.text = "Unsent draft"
        device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text("Unsent draft"))
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        mark("menu_open")
        val edit = device.openMessageMenu(message, editLabel)
        assertTrue("the message menu should hide the warm keyboard", waitForIme(visible = false))
        SystemClock.sleep(MENU_HOLD_MS)

        edit.tapAtRelease("edit_open", mark)
        SystemClock.sleep(FLIGHT_OBSERVATION_MS)
        device.awaitNode(By.res(COMPOSER_EDIT_CANCEL_TAG))
        assertTrue("keyboard should return on the second edit handoff", waitForIme(visible = true))
        device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text(message))
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        device.cancelEdit("cancel_open", mark)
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

    /** Resolve the node before timing the tap. The action marker immediately precedes touchscreen release. */
    private fun UiObject2.tapAtRelease(
        label: String,
        mark: (String) -> Unit,
    ) {
        val center = visibleCenter
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val x = center.x.toFloat()
        val y = center.y.toFloat()
        val down = SystemClock.uptimeMillis()

        /** Include delivery in the measured interval, excluding accessibility lookup and finger dwell. */
        fun send(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                mark(if (action == MotionEvent.ACTION_UP) label else "down_$label")
                check(automation.injectInputEvent(event, true)) { "Touch rejected for $label" }
            } finally {
                event.recycle()
            }
        }

        send(MotionEvent.ACTION_DOWN)
        SystemClock.sleep(48L)
        send(MotionEvent.ACTION_UP)
    }

    /** Taps Cancel and waits for the edit controls to clear. */
    private fun UiDevice.cancelEdit(
        label: String,
        mark: (String) -> Unit,
    ) {
        awaitNode(By.res(COMPOSER_EDIT_CANCEL_TAG)).tapAtRelease(label, mark)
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
        readAtNewest: Boolean = false,
        reducedMotion: Boolean = false,
    ): ConversationController {
        val records = fixtureRecords()
        val latest = records.last()
        val anchor = if (readAtNewest) null else savedAnchor(latest.messageIdHex)
        val projection = if (readAtNewest) readProjection(latest) else null
        val preview = if (readAtNewest) TimelineProjector.toAppMessageRecord(latest) else null
        val group = conversationTimelineTestGroup()
        val members = conversationTimelineMemberSnapshot()
        val chat = ChatListItem(group, preview, null, 1, members, projection = projection)
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = members,
                initialChatListRow = projection,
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
                    CompositionLocalProvider(
                        LocalSystemAnimationsEnabled provides if (reducedMotion) false else null,
                        LocalComposerEditGeometryObserver provides { samples.add(System.nanoTime() to it) },
                    ) {
                        Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                            RecordedChatRoute(startOnList, appState, chat) { back ->
                                ConversationScreen(
                                    appState = appState,
                                    chat = chat,
                                    controller = controller,
                                    onBack = back,
                                    surfaceState = androidx.compose.runtime.remember { ConversationSurfaceState() },
                                    restoredScrollSnapshot = anchor,
                                )
                            }
                        }
                    }
                }
            }
        }
        return controller
    }

    /** A chat whose last visible row and read position match the loaded transcript. */
    private fun readProjection(latest: TimelineMessageRecordFfi) =
        notificationChatListRow().copy(
            lastMessage =
                notifiedMessagePreview().copy(
                    messageIdHex = latest.messageIdHex,
                    sender = latest.sender,
                    senderDisplayName = "You",
                    plaintext = latest.plaintext,
                    timelineAt = latest.timelineAt,
                ),
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = latest.messageIdHex,
            lastReadTimelineAt = latest.timelineAt,
            activitySortAt = latest.timelineAt,
            updatedAt = latest.timelineAt,
        )

    /** Restore the last keyed row for the explicit anchor and keyboard tests. */
    private fun savedAnchor(messageId: String) =
        ConversationScrollSnapshot(
            firstVisibleItemIndex = 0,
            firstVisibleItemScrollOffset = 0,
            anchorItemId = "msg:$messageId",
            anchorMessageIdHex = messageId,
        )

    private fun fixtureRecords() =
        listOf(
            timelineRecord("1".repeat(64), 100uL, "What time are we meeting on Saturday?"),
            timelineRecord(
                "2".repeat(64),
                200uL,
                WRAPPED_MESSAGE,
            ).copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID),
            timelineRecord(
                "3".repeat(64),
                300uL,
                "The bookshop opens at ten.",
            ).copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID),
        )

    private companion object {
        const val WRAPPED_MESSAGE =
            "Meet me at the bookshop across from the station at ten. " +
                "We can pick up something for lunch on the walk to the park."
        const val TIMEOUT_MS = 5_000L
        const val MENU_HOLD_MS = 550L
        const val FLIGHT_OBSERVATION_MS = 650L
        const val INSPECTION_PAUSE_MS = 900L
    }
}
