package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.allViews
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
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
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
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_COLLAPSE_LINE_LIMIT
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageReplySwipeMetrics
import dev.ipf.whitenoise.android.ui.conversation.messages.messageReplySwipeGlyphTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import dev.ipf.whitenoise.android.waitUntil
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val GESTURE_WAIT_MS = 5_000L
private const val SETTLE_MS = 750L
private const val DRAFT = "I can bring the map"

/** Records physical gestures against production message rows and the composer on the Android frame clock. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationGestureMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context = instrumentation.targetContext
    private val cancelReply = By.desc(context.getString(R.string.cancel_reply))
    private val jump = By.descContains(context.getString(R.string.jump_to_newest))
    private val first = timelineRecord("a1".repeat(32), 41uL, "Meet at the trailhead at nine?")
    private val second = timelineRecord("a2".repeat(32), 42uL, "Should we bring a paper map?")

    /** A visible swipe cue is required even for gestures expected to leave no reply. */
    @Test
    fun releaseShortReverseAndCancelReplySwipes() =
        record("reply_cancel", listOf(first, second)) { fixture, mark ->
            val drag = replyDrag(second)
            mark("short")
            drag.swipe(peak = 0.65f)
            assertNoReply(fixture)
            mark("overdrag")
            drag.swipe(peak = 1.65f, reverseTo = 0.35f) { mark("reverse") }
            assertNoReply(fixture)
            mark("armed")
            drag.swipe(peak = 1.65f, cancel = true) { mark("cancel") }
            assertNoReply(fixture)
            mark("regrab_start")
            drag.swipe(peak = 0.8f)
            // Reuse the same measured origin without a second accessibility lookup during the spring.
            mark("regrab")
            drag.swipe(peak = 0.55f)
            assertNoReply(fixture)
        }

    /** The first swipe raises the keyboard. A second target and dismissal must preserve the typed draft. */
    @Test
    fun swipeReplyChangeTargetAndDismissWithDraft() =
        record("reply_commit", listOf(first, second)) { fixture, mark ->
            val initial = replyDrag(second)
            mark("reply_closed")
            initial.swipe(peak = 1.65f) { mark("release_closed") }
            node(cancelReply)
            SystemClock.sleep(SETTLE_MS)
            assertReply(fixture, second.messageIdHex, keyboard = true)
            mark("draft")
            node(By.res(COMPOSER_EDITOR_VIEWPORT_TAG)).text = DRAFT
            node(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text(DRAFT))
            SystemClock.sleep(SETTLE_MS)
            val change = replyDrag(first)
            mark("change_target")
            change.swipe(peak = 1.65f) { mark("release_open") }
            SystemClock.sleep(SETTLE_MS)
            assertReply(fixture, first.messageIdHex, keyboard = true)
            node(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text(DRAFT))
            val dismiss = node(cancelReply)
            mark("dismiss")
            dismiss.click()
            assertTrue(device.wait(Until.gone(cancelReply), GESTURE_WAIT_MS))
            SystemClock.sleep(SETTLE_MS)
            assertReply(fixture, null, keyboard = true)
            node(By.res(COMPOSER_EDITOR_VIEWPORT_TAG).text(DRAFT))
            mark("hide_ime")
            device.pressBack()
            SystemClock.sleep(SETTLE_MS)
            assertReply(fixture, null, keyboard = false)
        }

    /** Follow a real quote to an offscreen original and return through the localized newest control. */
    @Test
    fun tapReplyPreviewAndJumpBackToNewest() {
        val original = history[14]
        val quote = second.copy(replyToMessageIdHex = original.messageIdHex)
        record("reply_preview", listOf(first, quote)) { fixture, mark ->
            assertFalse(fixture.latest().containsRow(original))
            // The quote is merged into the message for accessibility. Tap its upper third on the wide text row.
            val bounds = node(By.textContains(original.plaintext)).visibleBounds
            mark("tap_quote")
            assertTrue(device.click(bounds.centerX(), bounds.top + bounds.height() / 3))
            fixture.awaitViewport { viewport ->
                viewport.mode is ConversationScrollMode.ReadingHistory && viewport.containsRow(original)
            }
            val button = node(jump)
            SystemClock.sleep(SETTLE_MS)
            val landed = fixture.latest()
            val row = landed.row(original)
            assertTrue("Original clears the composer", row.offsetPx >= landed.viewportStartOffsetPx)
            assertTrue("Original clears the header", row.offsetPx + row.sizePx <= landed.viewportEndOffsetPx)
            assertFalse("The quote is offscreen", landed.containsRow(quote))
            mark("return")
            button.click()
            fixture.awaitTail()
            assertTrue(device.wait(Until.gone(jump), GESTURE_WAIT_MS))
            node(By.textContains(quote.plaintext))
            SystemClock.sleep(SETTLE_MS)
        }
    }

    /** The end of the preview and the newly revealed continuation must share the settled viewport. */
    @Test
    fun expandLongMessageAtReadMore() {
        val lines = (1..(MESSAGE_COLLAPSE_LINE_LIMIT + 50)).joinToString("\n") { "Trail marker $it" }
        val long = first.copy(plaintext = lines)
        record("expand_body", listOf(long, second)) { fixture, mark ->
            val label = By.text(context.getString(R.string.message_read_more))
            val more = node(label)
            val preview = fixture.latest().row(long)
            mark("expand")
            more.click()
            fixture.awaitViewport { sample ->
                sample.containsRow(long) && sample.row(long).sizePx > preview.sizePx
            }
            assertTrue(device.wait(Until.gone(label), GESTURE_WAIT_MS))
            SystemClock.sleep(SETTLE_MS)
            val viewport = fixture.latest()
            val expanded = viewport.row(long)
            val growth = expanded.sizePx - preview.sizePx
            val continuation = expanded.offsetPx + growth
            assertTrue("Body grew by more than one screen", growth > viewport.viewportHeightPx)
            assertTrue("New lines are above the composer", continuation > viewport.viewportStartOffsetPx)
            assertTrue("Preview still reaches the reader", continuation < viewport.viewportEndOffsetPx)
            assertTrue("Expansion must not jump to the end", viewport.canScrollBackward)
        }
    }

    /** Wait for a live accessibility node before measuring a gesture origin. */
    private fun node(selector: BySelector): UiObject2 {
        val result = device.wait(Until.findObject(selector), GESTURE_WAIT_MS)
        return checkNotNull(result) { "Missing $selector" }
    }

    /** Measure the actual row centre and mirror the reply threshold in RTL. */
    private fun replyDrag(row: TimelineMessageRecordFfi): ReplyDrag {
        val y = node(By.textContains(row.plaintext)).visibleBounds.centerY().toFloat()
        val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val threshold = MessageReplySwipeMetrics.Threshold.value * context.resources.displayMetrics.density
        return ReplyDrag(
            x = device.displayWidth * if (rtl) 0.65f else 0.35f,
            y = y,
            threshold = if (rtl) -threshold else threshold,
            verifyCue = { assertReplyCue(row, visible = true) },
        )
    }

    /** The glyph sits behind the full-width row and can be pruned from the Android accessibility tree. */
    private fun assertReplyCue(
        row: TimelineMessageRecordFfi,
        visible: Boolean,
    ) {
        val tag = hasTestTag(messageReplySwipeGlyphTestTag(row.messageIdHex))
        scenario.scenario.onActivity { activity ->
            val root =
                activity.window.decorView.allViews
                    .filterIsInstance<ViewRootForTest>()
                    .single()
            val glyphs = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).filter(tag::matches)
            assertEquals("Swipe glyph count for ${row.messageIdHex}", if (visible) 1 else 0, glyphs.size)
            if (visible) {
                val glyph = glyphs.single()
                val reply = hasContentDescription(context.getString(R.string.reply))
                assertTrue("Swipe exposes the reply arrow", hasAnyDescendant(reply).matches(glyph))
                assertTrue("Reply arrow is visible", !glyph.boundsInRoot.isEmpty && glyph.computeEffectiveAlpha() > 0f)
            }
        }
    }

    /** A short, reversed or cancelled swipe must leave neither a cue nor an active reply. */
    private fun assertNoReply(fixture: GestureTranscript) {
        SystemClock.sleep(SETTLE_MS)
        assertReplyCue(fixture.newest, visible = false)
        assertFalse(device.hasObject(cancelReply))
        assertReply(fixture, null, keyboard = false)
    }

    /** Wait for, then check, both the controller target and the real window inset after the swipe. */
    private fun assertReply(
        fixture: GestureTranscript,
        target: String?,
        keyboard: Boolean,
    ) {
        // Elapsed time does not show that the keyboard finished opening or closing.
        waitUntil(GESTURE_WAIT_MS) { runCatching { checkReply(fixture, target, keyboard) }.isSuccess }
        checkReply(fixture, target, keyboard)
    }

    /** Checks once that the reply target is [target] and the keyboard inset matches [keyboard]. */
    private fun checkReply(
        fixture: GestureTranscript,
        target: String?,
        keyboard: Boolean,
    ) {
        scenario.scenario.onActivity { activity ->
            assertEquals("Reply target", target, fixture.controller.replyingTo?.messageIdHex)
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
            val ime = WindowInsetsCompat.Type.ime()
            assertEquals("Keyboard visibility", keyboard, insets.isVisible(ime))
            if (keyboard) assertTrue("Keyboard must be docked", insets.getInsets(ime).bottom > 0)
        }
    }

    /** Start each gesture from the newest message with the keyboard hidden. */
    private fun record(
        name: String,
        tail: List<TimelineMessageRecordFfi>,
        exercise: (GestureTranscript, (String) -> Unit) -> Unit,
    ) {
        val fixture = GestureTranscript(history + tail)
        try {
            scenario.scenario.traceMotionFrames(name) { mark ->
                mark("mount")
                mount(fixture)
                fixture.awaitTail()
                SystemClock.sleep(SETTLE_MS)
                assertReply(fixture, null, keyboard = false)
                exercise(fixture, mark)
            }
        } finally {
            scenario.scenario.onActivity { fixture.controller.onCleared() }
        }
    }

    /** Keep the real resize behaviour and expose viewport changes to the gesture assertions. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Suppress("DEPRECATION")
    private fun mount(fixture: GestureTranscript) {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.window.applyPreComposeWindowBackground(AppThemeMode.Amoled, systemDarkTheme = true)
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    CompositionLocalProvider(LocalConversationScrollEvidenceSink provides fixture) {
                        Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                            ConversationScreen(fixture.appState, fixture.chat, fixture.controller, onBack = {})
                        }
                    }
                }
            }
        }
    }

    private val history =
        (1..40).map { index ->
            timelineRecord(index.toString(16).padStart(64, '0'), index.toULong(), "North trail checkpoint $index")
        }
}

/** Sends elapsed-time moves without an idle wait between samples. Stop at the peak to verify real recognition. */
private class ReplyDrag(
    private val x: Float,
    private val y: Float,
    private val threshold: Float,
    private val verifyCue: () -> Unit,
) {
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private var down = 0L
    private var current = 0f

    /** [peak] and [reverseTo] use multiples of the production reply threshold, independent of pixel density. */
    fun swipe(
        peak: Float,
        reverseTo: Float? = null,
        cancel: Boolean = false,
        onPeak: () -> Unit = {},
    ) {
        current = 0f
        down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN)
        var ended = false
        try {
            moveTo(peak)
            verifyCue()
            onPeak()
            if (reverseTo != null) moveTo(reverseTo)
            send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
            ended = true
        } finally {
            if (!ended) send(MotionEvent.ACTION_CANCEL)
        }
    }

    /** Interpolate from the current displacement so a reversal starts under the finger. */
    private fun moveTo(target: Float) {
        val start = current
        val begin = SystemClock.uptimeMillis()
        val duration = 288L
        do {
            SystemClock.sleep(8L)
            val elapsed = SystemClock.uptimeMillis() - begin
            val progress = (elapsed.toFloat() / duration).coerceAtMost(1f)
            current = start + (target - start) * progress
            send(MotionEvent.ACTION_MOVE)
        } while (elapsed < duration)
    }

    /** Keep the same down time through the entire drag, including cancellation. */
    private fun send(action: Int) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x + current * threshold, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, action != MotionEvent.ACTION_MOVE)) { "Gesture injection failed" }
        } finally {
            event.recycle()
        }
    }
}

/** Scripted read history owned by the fixture account. No network, sends or preference changes. */
private class GestureTranscript(
    rows: List<TimelineMessageRecordFfi>,
) : ConversationScrollEvidenceSink {
    private val group = conversationTimelineTestGroup()
    private val members = conversationTimelineMemberSnapshot()
    val newest = rows.last()
    private val stream = ScriptedConversationTimelineSubscription(timelinePage(*rows.toTypedArray()))
    private val live = ScriptedConversationLiveSubscriptions(listOf(stream), group)
    val appState = conversationTimelineTestAppState(live.subscriptions)
    private val projection =
        notificationChatListRow().copy(
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = newest.messageIdHex,
            lastReadTimelineAt = newest.timelineAt,
        )
    val chat = ChatListItem(group, null, null, 1, members, projection = projection)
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

    /** Record the visible result of scrolling independently of the requested destination. */
    override fun onViewport(snapshot: ConversationViewportEvidence) {
        viewport.value = snapshot
    }

    /** Only measured viewports count as evidence that a scroll has landed. */
    override fun onWrite(write: ConversationScrollWriteEvidence) = Unit

    /** Require an observed viewport before comparing row offsets. */
    fun latest(): ConversationViewportEvidence = checkNotNull(viewport.value)

    /** Wait for the last message to reach the pinned edge before measuring the next gesture. */
    fun awaitTail() {
        awaitViewport { sample ->
            sample.mode == ConversationScrollMode.FollowingTail &&
                !sample.canScrollBackward &&
                sample.containsRow(newest)
        }
    }

    /** Resume on the first matching layout, even if the device skipped an intermediate frame. */
    fun awaitViewport(ready: (ConversationViewportEvidence) -> Boolean) {
        runBlocking {
            withTimeout(GESTURE_WAIT_MS) { viewport.filterNotNull().first { sample -> ready(sample) } }
        }
    }
}

/** Find a message by stable key across insertions and changes in grouping. */
private fun ConversationViewportEvidence.containsRow(row: TimelineMessageRecordFfi): Boolean {
    val key = "msg:${row.messageIdHex}"
    return visibleItems.any { it.key == key }
}

/** Require exactly one visible instance of the message when comparing its position. */
private fun ConversationViewportEvidence.row(row: TimelineMessageRecordFfi): ConversationVisibleItemEvidence {
    val key = "msg:${row.messageIdHex}"
    return visibleItems.single { it.key == key }
}
