package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.PointF
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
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
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDITOR_VIEWPORT_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.injectTouchPath
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val SEND_DRAFT = "Pack the map\nMeet by the bridge"
internal const val SEND_SETTLE_MS = 750L

/** Records the production send route, composer, reaction rail and selection gestures at platform speed. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationSendMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    internal val device = UiDevice.getInstance(instrumentation)
    internal val context = instrumentation.targetContext
    internal val density = context.resources.displayMetrics.density
    private val resize = By.desc(context.getString(R.string.composer_resize))

    /** Require an intermediate painted frame with the real input method docked. */
    @Test
    fun acceptMultilineDraftAboveKeyboard() = recordSend(history = false)

    /** Accept from outside the live window and verify the resulting scroll requests and measured edge. */
    @Test
    fun acceptMultilineDraftFromHistory() = recordSend(history = true)

    /** Exercise the real resize drag, then invoke the two production accessibility actions. */
    @Test
    fun dragComposerAndToggleFullScreen() {
        val draft = (1..5).joinToString("\n") { "Stop $it on the ridge" }
        recordChat("composerResize", SendMotionTranscript(draft)) { mark ->
            mark("keyboard")
            openKeyboard()
            val initial = node(resize).visibleBounds
            val start = PointF(initial.exactCenterX(), initial.top + 3f * density)
            mark("resizeDrag")
            injectTouchPath(start, PointF(start.x, start.y - 84f * density), steps = 32, stepMs = 8L)
            SystemClock.sleep(SEND_SETTLE_MS)
            val manualTop = node(resize).visibleBounds.top
            assertTrue("Manual height must grow", manualTop < initial.top)
            mark("fullScreen")
            performResize(R.string.composer_expand_full_screen)
            assertTrue("Full height must exceed manual", node(resize).visibleBounds.top < manualTop)
            mark("automatic")
            performResize(R.string.composer_collapse)
            assertDockedIme()
            assertEquals(initial.top, node(resize).visibleBounds.top)
        }
    }

    /** Toggle the first and last pill from the same real quick-reaction affordance. */
    @Test
    fun addFirstReactionAndRemoveLast() = recordReactionChanges()

    /** Extend the popup handoff case beyond the original viewport and shrink the range before release. */
    @Test
    fun holdSelectionAtEdgeThenReverse() = recordRangeSelection()

    /** Seed a selection from the press that opened the action disclosure. */
    @Test
    fun selectMessageTextAndReturn() = recordMessageSelection()

    /** Exercise reader selection and Back with a fixture-local copy callback. */
    @Test
    fun selectTextAttachmentPassageAndReturn() = recordReaderSelection()

    /** Verify acceptance independently through publisher input, draft, canonical row and viewport. */
    private fun recordSend(history: Boolean) {
        val fixture = SendMotionTranscript(SEND_DRAFT, history)
        recordChat(if (history) "sendHistory" else "sendKeyboard", fixture) { mark ->
            if (!history) {
                mark("keyboard")
                openKeyboard()
            }
            fixture.writes.clear()
            mark("send")
            node(By.desc(context.getString(R.string.send))).click()
            SystemClock.sleep(SEND_SETTLE_MS)
            fixture.awaitSent(SEND_DRAFT)
            scenario.scenario.onActivity {
                assertEquals(listOf(SEND_DRAFT), fixture.published.toList())
                assertNull(fixture.draftText())
                if (!history) assertTrue("No intermediate flight painted", fixture.paintedFlight)
            }
            if (history) {
                assertTrue(fixture.writes.isNotEmpty() && fixture.writes.none { it.animated })
            } else {
                assertDockedIme()
            }
            mark("landed")
            SystemClock.sleep(SEND_SETTLE_MS)
        }
    }

    /** Settle the keyboard before comparing composer positions or starting the send flight. */
    private fun openKeyboard() {
        node(By.res(COMPOSER_EDITOR_VIEWPORT_TAG)).click()
        SystemClock.sleep(SEND_SETTLE_MS)
        assertDockedIme()
    }

    /** Confirm actual IME clearance for the composer. */
    private fun assertDockedIme() {
        scenario.scenario.onActivity {
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(it.window.decorView))
            assertTrue("Keyboard must be docked", insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0)
        }
    }

    /** The resize leaf keeps its description while Android updates its action label. Invoke the named action once. */
    private fun performResize(labelId: Int) {
        val description = context.getString(R.string.composer_resize)
        val label = context.getString(labelId)
        val deadline = SystemClock.uptimeMillis() + 5_000L
        do {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val target = root?.nodes()?.firstOrNull { it.contentDescription?.toString() == description }
            if (target != null && target.refresh()) {
                val action = target.actionList.singleOrNull { it.label?.toString() == label }
                if (action != null) {
                    assertTrue("Could not perform $label", target.performAction(action.id))
                    SystemClock.sleep(SEND_SETTLE_MS)
                    return
                }
            }
            SystemClock.sleep(50L)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Missing resize action $label")
    }

    /** Walk Compose virtual children, including the node that owns the custom resize action. */
    private fun AccessibilityNodeInfo.nodes(): Sequence<AccessibilityNodeInfo> =
        sequence {
            yield(this@nodes)
            for (index in 0 until childCount) {
                val child = getChild(index) ?: continue
                yieldAll(child.nodes())
            }
        }

    /** Resolve live nodes afresh after popup, layout and window changes. */
    internal fun node(selector: BySelector): UiObject2 {
        val result = device.wait(Until.findObject(selector), 5_000L)
        return checkNotNull(result) { "Missing $selector" }
    }

    /** Use a touchscreen hold on the measured row, including when a popup will take focus. */
    internal fun hold(selector: BySelector) {
        val bounds = node(selector).visibleBounds
        assertTrue(device.swipe(bounds.centerX(), bounds.centerY(), bounds.centerX(), bounds.centerY(), 185))
        SystemClock.sleep(SEND_SETTLE_MS)
    }

    /** Let the production screen restore its entry before injecting input. */
    internal fun recordChat(
        name: String,
        fixture: SendMotionTranscript,
        exercise: ((String) -> Unit) -> Unit,
    ) {
        record(name, { fixture.Chat() }, fixture) { mark ->
            fixture.awaitEntry()
            SystemClock.sleep(SEND_SETTLE_MS)
            exercise(mark)
        }
    }

    /** Keep input, real frame reporting and controller disposal in the same activity lifetime. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Suppress("DEPRECATION")
    internal fun record(
        name: String,
        content: @Composable () -> Unit,
        fixture: SendMotionTranscript? = null,
        exercise: ((String) -> Unit) -> Unit,
    ) {
        try {
            scenario.scenario.traceMotionFrames(name) { mark ->
                mark("mount")
                scenario.scenario.onActivity { activity ->
                    activity.enableEdgeToEdge()
                    fixture?.seedReactionRows()
                    activity.window.applyPreComposeWindowBackground(AppThemeMode.Amoled, systemDarkTheme = true)
                    activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    activity.setContent {
                        WhiteNoiseTheme(darkTheme = true, amoled = true) {
                            Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) { content() }
                        }
                    }
                }
                exercise(mark)
            }
        } finally {
            scenario.scenario.onActivity { fixture?.controller?.onCleared() }
        }
    }
}
