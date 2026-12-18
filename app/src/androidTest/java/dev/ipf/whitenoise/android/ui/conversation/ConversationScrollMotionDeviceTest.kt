package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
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
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDITOR_VIEWPORT_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val TIMEOUT_MS = 10_000L
private const val RECORDING_HOLD_MS = 900L

/** Records history, jump and two live appends with the production list on the device's frame clock. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationScrollMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** A short row slides in, then the numbered message opens at line one. */
    @Test
    fun jumpAndReceiveWithKeyboardClosed() = recordArrivals(openKeyboard = false)

    /** Repeat in the shorter reading viewport above a docked keyboard. */
    @Test
    fun jumpAndReceiveWithKeyboardOpen() = recordArrivals(openKeyboard = true)

    /** Holds each settled state long enough to distinguish the transitions in a screen recording. */
    private fun recordArrivals(openKeyboard: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val jump = By.descContains(instrumentation.targetContext.getString(R.string.jump_to_newest))
        val fixture = ScrollMotionFixture()
        try {
            scenario.scenario.traceMotionFrames(if (openKeyboard) "scroll_open" else "scroll_closed") { mark ->
                mark("mount")
                mount(fixture)
                fixture.awaitInitialTail()
                SystemClock.sleep(RECORDING_HOLD_MS)
                mark("drag")
                dragHistory(device)
                device.awaitNode(jump)
                SystemClock.sleep(RECORDING_HOLD_MS)
                if (openKeyboard) {
                    mark("keyboard")
                    device.awaitNode(By.res(COMPOSER_EDITOR_VIEWPORT_TAG)).click()
                    SystemClock.sleep(RECORDING_HOLD_MS)
                }
                assertKeyboard(openKeyboard)
                mark("jump")
                device.awaitNode(jump).click()
                fixture.awaitInitialTail()
                assertTrue(device.wait(Until.gone(jump), TIMEOUT_MS))
                SystemClock.sleep(RECORDING_HOLD_MS)
                assertKeyboard(openKeyboard)
                mark("short")
                fixture.receiveShortMessage()
                SystemClock.sleep(RECORDING_HOLD_MS)
                mark("tall")
                fixture.receiveTallMessage()
                SystemClock.sleep(RECORDING_HOLD_MS)
                assertKeyboard(openKeyboard)
                assertTrue("A placed arrival keeps the jump control hidden", device.wait(Until.gone(jump), TIMEOUT_MS))
            }
        } finally {
            scenario.scenario.onActivity { fixture.controller.onCleared() }
        }
    }

    /** Pace moves by elapsed time. Waiting for the app on every move turns one drag into uneven steps. */
    private fun dragHistory(device: UiDevice) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val x = device.displayWidth / 2f
        val start = device.displayHeight / 4f
        val end = 3f * start
        val down = SystemClock.uptimeMillis()

        /** Injects one point of the drag without waiting for the app between moves. */
        fun send(
            action: Int,
            y: Float,
        ) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(event, action != MotionEvent.ACTION_MOVE)) { "Drag injection failed" }
            } finally {
                event.recycle()
            }
        }

        send(MotionEvent.ACTION_DOWN, start)
        val begin = SystemClock.uptimeMillis()
        try {
            for (step in 1..120) {
                val remaining = begin + step * 8L - SystemClock.uptimeMillis()
                if (remaining > 0) SystemClock.sleep(remaining)
                val fraction = ((SystemClock.uptimeMillis() - begin) / 960f).coerceIn(0f, 1f)
                send(MotionEvent.ACTION_MOVE, start + (end - start) * fraction)
            }
            SystemClock.sleep(100L)
            send(MotionEvent.ACTION_UP, end)
        } catch (failure: IllegalStateException) {
            send(MotionEvent.ACTION_CANCEL, end)
            throw failure
        }
    }

    /** Mounts the conversation with Android's actual keyboard resize and animation handling. */
    @Suppress("DEPRECATION")
    private fun mount(fixture: ScrollMotionFixture) {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.window.applyPreComposeWindowBackground(AppThemeMode.Amoled, systemDarkTheme = true)
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            activity.setContent { WhiteNoiseTheme(darkTheme = true, amoled = true) { fixture.Content() } }
        }
    }

    /** Requires a docked IME for the open run so the reading height actually changes. */
    private fun assertKeyboard(open: Boolean) {
        scenario.scenario.onActivity { activity ->
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
            val ime = WindowInsetsCompat.Type.ime()
            assertEquals("Keyboard visibility", open, insets.isVisible(ime))
            if (open) assertTrue("Keyboard must be docked", insets.getInsets(ime).bottom > 0)
        }
    }

    /** Resolves a visible control again after settling, since scrolling can replace its node. */
    private fun UiDevice.awaitNode(selector: BySelector): UiObject2 =
        checkNotNull(wait(Until.findObject(selector), TIMEOUT_MS)) { "Missing control matching $selector" }
}

/** Feeds synthetic rows through the real subscription and observes the occlusion-aware reading viewport. */
private class ScrollMotionFixture : ConversationScrollEvidenceSink {
    private val group = conversationTimelineTestGroup()
    private val members = conversationTimelineMemberSnapshot()
    private val history =
        (1..40).map { index ->
            val row = timelineRecord(index.toString(16).padStart(64, '0'), index.toULong(), "Trail update $index")
            if (index % 3 == 0) row.copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID) else row
        }
    private val short = timelineRecord("e1".repeat(32), 41uL, "Here are the directions.")
    private val tall = timelineRecord("e2".repeat(32), 42uL, (1..48).joinToString("\n") { "Trail marker $it" })
    private val window = ScriptedConversationTimelineSubscription(timelinePage(*history.toTypedArray()))
    private val live = ScriptedConversationLiveSubscriptions(listOf(window), group)
    private val appState = conversationTimelineTestAppState(live.subscriptions)
    private val projection =
        notificationChatListRow().copy(
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = history.last().messageIdHex,
            lastReadTimelineAt = history.last().timelineAt,
        )
    private val chat = ChatListItem(group, null, null, 1, members, projection = projection)
    val controller =
        ConversationController(
            appState,
            group,
            initialMemberSnapshot = members,
            initialChatListRow = projection,
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
        )
    private val viewport = MutableStateFlow<ConversationViewportEvidence?>(null)

    /** Publishes the latest measured rows to the checks for each landing. */
    override fun onViewport(snapshot: ConversationViewportEvidence) {
        viewport.value = snapshot
    }

    /** Ignores scroll requests because only the resulting viewport proves where a row landed. */
    override fun onWrite(write: ConversationScrollWriteEvidence) = Unit

    /** Exposes only the accessibility tags the production controls already provide. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun Content() {
        CompositionLocalProvider(LocalConversationScrollEvidenceSink provides this) {
            Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                ConversationScreen(appState = appState, chat = chat, controller = controller, onBack = {})
            }
        }
    }

    /** Both the initial open and the jump must physically reach the newest row. */
    fun awaitInitialTail() = awaitTail(history.last().messageIdHex)

    /** A normal incoming row keeps following the tail. */
    fun receiveShortMessage() {
        window.emitWindow(timelinePage(*(history + short).toTypedArray()))
        awaitTail(short.messageIdHex)
    }

    /** A taller-than-screen arrival places the first line at the top, clear of the composer. */
    fun receiveTallMessage() {
        window.emitWindow(timelinePage(*(history + short + tall).toTypedArray()))
        val landing =
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    viewport.filterNotNull().first {
                        (it.mode as? ConversationScrollMode.ReadingHistory)?.anchorMessageId == tall.messageIdHex
                    }
                }
            }
        val row = landing.visibleItems.single { it.key == "msg:${tall.messageIdHex}" }
        assertTrue("The recorded row must exceed the reading viewport", row.sizePx > landing.viewportEndOffsetPx)
        assertEquals("First line at the reading top", landing.viewportEndOffsetPx, row.offsetPx + row.sizePx)
    }

    /** Uses the measured list and settled reading mode, independent of animation duration. */
    private fun awaitTail(messageId: String) {
        runBlocking {
            withTimeout(TIMEOUT_MS) {
                viewport.filterNotNull().first { sample ->
                    sample.mode == ConversationScrollMode.FollowingTail &&
                        !sample.canScrollBackward &&
                        sample.visibleItems.any { it.key == "msg:$messageId" }
                }
            }
        }
    }
}
