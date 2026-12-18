package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Replays the excursion past Layout and a cancelled reorder against the full editor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerShortcutDragMotionTest {
    @get:Rule val rule = createComposeRule()
    private val more = ComposerShortcut.More
    private val camera = ComposerShortcut.Camera
    private val edit = ComposerToolbarEditState(ComposerToolbarSettings(listOf(camera, more)))

    /** A slot can be correctly positioned in semantics but obscured by the opaque chip drawn after it. */
    @Test
    fun liftedIconPaintsOverAutomatic() {
        render()
        val source =
            rule
                .onNodeWithTag("composer.shortcut.more")
                .fetchSemanticsNode()
                .boundsInRoot.center
        val chip =
            rule
                .onNodeWithText("Automatic")
                .fetchSemanticsNode()
                .boundsInRoot.center
        val before = rule.onRoot().captureToImage().toPixelMap()
        rule.runOnIdle {
            edit.start(more, source)
            edit.drag(chip - source)
            assertNull(edit.insertion)
        }
        rule.waitForIdle()
        val after = rule.onRoot().captureToImage().toPixelMap()
        val changed =
            (-10..10).sumOf { dx ->
                (-10..10).count { dy ->
                    val x = chip.x.toInt() + dx
                    val y = chip.y.toInt() + dy
                    after[x, y] != before[x, y]
                }
            }
        assertTrue("The held Plus must draw over the chip at the pointer", changed > 20)
    }

    /** CANCEL reverses the hover visually and leaves the persisted order untouched. */
    @Test
    fun cancellingReorderReturnsIconAndNeighbourWithoutSaving() {
        render()
        val source = rule.onNodeWithTag("composer.shortcut.more")
        val neighbour = rule.onNodeWithTag("composer.shortcut.camera")
        val origin = source.fetchSemanticsNode().boundsInRoot.center
        val first = neighbour.fetchSemanticsNode().boundsInRoot.center
        val target = first - Offset(10f, 0f)
        source.performTouchInput {
            down(center)
            advanceEventTime(600)
            moveBy(target - origin)
        }
        rule.waitForIdle()
        assertEquals(more, edit.previewSettings.shortcuts.first())
        assertEquals(origin.x, neighbour.centerX(), 1f)
        rule.mainClock.autoAdvance = false
        source.performTouchInput { cancel() }
        // The release spring starts only after the restored slot reports its placed bounds.
        rule.waitForIdle()
        repeat(5) {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
        }
        rule.runOnIdle {
            val release = checkNotNull(edit.release)
            assertTrue(release.returning && release.placed)
            assertEquals(target.x, release.from.x, 1f)
            assertEquals(origin.x, checkNotNull(release.target).x, 1f)
        }
        val lifted = rule.onNodeWithTag("composer.toolbar.lifted.more")
        val moving = lifted.centerX()
        val returning = neighbour.centerX()
        assertTrue("expected ${target.x} < icon $moving < ${origin.x}", moving > target.x && moving < origin.x)
        assertTrue(
            "expected ${first.x} < neighbour $returning < ${origin.x}",
            returning > first.x && returning < origin.x,
        )
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        lifted.assertDoesNotExist()
        assertNull(edit.release)
        assertEquals(origin.x, source.centerX(), 1f)
        assertEquals(first.x, neighbour.centerX(), 1f)
        assertEquals(listOf(camera, more), edit.draft.shortcuts)
    }

    /** Screen position of the moving semantics node on the current test frame. */
    private fun SemanticsNodeInteraction.centerX() = fetchSemanticsNode().boundsInRoot.center.x

    /** Leave motion enabled and reject any unexpected write during preview or cancellation. */
    private fun render() {
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    ComposerToolbarEditor(edit, false, { _, _ -> error("Unexpected save") }, {}, Modifier.fillMaxSize())
                }
            }
        }
        rule.waitForIdle()
    }
}
