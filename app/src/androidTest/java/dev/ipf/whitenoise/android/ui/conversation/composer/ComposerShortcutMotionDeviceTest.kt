package dev.ipf.whitenoise.android.ui.conversation.composer

import android.graphics.Point
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.common.accountActionColors
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val camera = ComposerShortcut.Camera
private val more = ComposerShortcut.More
private val gallery = ComposerShortcut.Gallery

/** The customization preview owns the lifted glyph. Only a live composer animates a new slot. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ComposerShortcutMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val edit = ComposerToolbarEditState(ComposerToolbarSettings(listOf(more, camera)))
    private val saves = mutableListOf<ComposerToolbarSettings>()

    /** Leave and reenter the drop zone, commit once and cancel a second valid reorder. */
    @Test
    fun hoverLeaveReorderAndCancelShortcut() {
        val scene =
            SettingsRecording(scenario) {
                ComposerToolbarEditor(
                    state = edit,
                    saving = false,
                    onSave = { settings, complete ->
                        saves += settings
                        complete(true)
                    },
                    onCancel = {},
                    modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                )
            }
        scene.hold(slot(camera))
        scenario.scenario.traceMotionFrames("shortcut_drag") { mark ->
            drag(scene, camera, more, false, mark)
            assertTrue(scene.find(slot(camera)).visibleCenter.x < scene.find(slot(more)).visibleCenter.x)
            drag(scene, more, camera, true, mark)
            scenario.scenario.onActivity {
                assertEquals(listOf(camera, more), edit.draft.shortcuts)
                assertEquals(listOf(edit.draft), saves)
                assertNull(edit.dragging)
                assertNull(edit.release)
            }
        }
    }

    /** Check the real order and target marker while the pointer is still held. */
    private fun drag(
        scene: SettingsRecording,
        source: ComposerShortcut,
        before: ComposerShortcut,
        cancel: Boolean,
        mark: (String) -> Unit,
    ) {
        val start = scene.find(slot(source)).visibleCenter
        val target = scene.find(slot(before)).visibleBounds
        val destination = Point(target.left + target.width() / 5, target.centerY())
        val outside = Point(destination.x, destination.y + target.height() * 3)
        val down = SystemClock.uptimeMillis()
        mark("lift_${source.id}")
        touch(down, MotionEvent.ACTION_DOWN, start)
        var finished = false
        try {
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 220L)
            scenario.scenario.onActivity { assertEquals(source, edit.dragging) }
            mark("leave_${source.id}")
            move(down, start, outside)
            scenario.scenario.onActivity { assertNull(edit.insertion) }
            mark("hover_${source.id}")
            move(down, outside, destination)
            scenario.scenario.onActivity {
                assertEquals(0, edit.insertion)
                assertEquals(source, edit.previewSettings.shortcuts.first())
                assertEquals(before, edit.draft.shortcuts.first())
            }
            mark(if (cancel) "cancel" else "drop")
            touch(down, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, destination)
            finished = true
        } finally {
            if (!finished) touch(down, MotionEvent.ACTION_CANCEL, start)
        }
        scene.hold(slot(source))
        scenario.scenario.onActivity { assertNull(edit.release) }
    }

    /** Exercise both sides of the marker's 120 ms fade with a stationary pointer at each end. */
    private fun move(
        down: Long,
        start: Point,
        end: Point,
    ) {
        val steps = 18
        for (step in 1..steps) {
            val x = start.x + (end.x - start.x) * step / steps
            val y = start.y + (end.y - start.y) * step / steps
            touch(down, MotionEvent.ACTION_MOVE, Point(x, y))
            SystemClock.sleep(16L)
        }
        SystemClock.sleep(320L)
    }

    /** Keep one physical pointer identity across the whole long press and drag. */
    private fun touch(
        down: Long,
        action: Int,
        point: Point,
    ) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(down, now, action, point.x.toFloat(), point.y.toFloat(), 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }

    /** Preserve the mounted pill while a slot appears between two siblings, then remove it and reverse the order. */
    @Test
    fun configuredPillReordersAndRevealsShortcut() {
        var order by mutableStateOf(listOf(more, camera))
        val cameraX = mutableListOf<Float>()
        val scene = SettingsRecording(scenario) { ConfiguredPill(order) { cameraX += it } }
        scene.hold(slot(camera))
        val firstX = scene.find(slot(more)).visibleCenter.x
        val secondX = scene.find(slot(camera)).visibleCenter.x
        assertTrue(firstX < secondX)
        scenario.scenario.traceMotionFrames("shortcut_slots") { mark ->
            mark("insert_gallery")
            scenario.scenario.onActivity {
                cameraX.clear()
                order = listOf(camera, gallery, more)
            }
            scene.hold(slot(gallery))
            scenario.scenario.onActivity {
                assertTrue("Expected a glide between slots", cameraX.any { it > firstX + 1 && it < secondX - 1 })
            }
            assertEquals(firstX, scene.find(slot(camera)).visibleCenter.x)
            assertEquals(secondX, scene.find(slot(gallery)).visibleCenter.x)
            assertTrue(scene.find(slot(more)).visibleCenter.x > secondX)
            mark("remove_gallery")
            scenario.scenario.onActivity { order = listOf(more, camera) }
            scene.absent(slot(gallery))
            scene.hold(slot(camera))
            assertEquals(firstX, scene.find(slot(more)).visibleCenter.x)
            assertEquals(secondX, scene.find(slot(camera)).visibleCenter.x)
        }
    }

    /** Production test tags follow shortcut identities across placement changes. */
    private fun slot(shortcut: ComposerShortcut) = By.res("composer.shortcut.${shortcut.id}")
}

/** Keep the same configured action row and its entrance gate as the bindings change. */
@Composable
@Suppress("FunctionNaming")
private fun ConfiguredPill(
    order: List<ComposerShortcut>,
    reportCameraX: (Float) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.BottomCenter) {
        val settings = ComposerToolbarSettings(order, ComposerToolbarLayout.AlwaysExpanded, rightShortcuts = emptySet())
        ComposerPill(
            textFieldValue = TextFieldValue("Trail map"),
            composerFocus = remember { FocusRequester() },
            emojiPickerOpen = false,
            onValueChange = {},
            onEmojiPickerToggle = {},
            onAttachmentsToggle = {},
            attachmentSheetOpen = false,
            onPickFromGallery = {},
            onPickDocument = {},
            hasCameraCapture = true,
            actionColors = accountActionColors(null),
            toolbar =
                ComposerToolbarBindings(
                    settings,
                    order,
                    mapOf(camera to {}, gallery to {}),
                    slotModifier = { shortcut ->
                        if (shortcut == camera) {
                            Modifier.onGloballyPositioned {
                                reportCameraX(it.positionOnScreen().x + it.size.width / 2f)
                            }
                        } else {
                            Modifier
                        }
                    },
                ),
            compactMeasurementWidth = maxWidth,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
