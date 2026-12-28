package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IdentityImageCrop
import dev.ipf.whitenoise.android.media.IdentityImageCropShape
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.media.identityImageMaxZoom
import dev.ipf.whitenoise.android.media.renderIdentityImageDraft
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/** That the crop surface answers the finger on it, and its controls and TalkBack actions without one. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class IdentityImageCropDialogTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test fun draggingThePictureMovesTheCropItPublishes() {
        val confirmed = show()
        composeRule.onNodeWithTag("identity_crop.canvas").performTouchInput { swipeRight() }
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        val crop = requireNotNull(confirmed.value) { "the surface must confirm a crop" }
        // A whole-width drag must carry the crop to its left bound. Asserting merely that it moved
        // would also pass on a stale gesture, where only the final increment of the swipe survives.
        assertTrue(
            "a full drag right must carry the crop to its left bound, but focus was ${crop.focusX}",
            crop.focusX <= LEFT_BOUND_FOCUS,
        )
    }

    /** Zooming in and moving left and up work through the visible controls, with no gesture on the picture. */
    @Test fun controlsAloneZoomInAndMoveTheCrop() {
        val confirmed = show()
        repeat(2) { composeRule.onNodeWithTag("identity_crop.zoom_in").performClick() }
        composeRule.onNodeWithTag("identity_crop.move_left").performClick()
        composeRule.onNodeWithTag("identity_crop.move_up").performClick()
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        val zoomedAndMoved = requireNotNull(confirmed.value) { "the surface must confirm a crop" }
        assertTrue("two zoom-in taps must enlarge the picture, was ${zoomedAndMoved.zoom}", zoomedAndMoved.zoom > 1.5f)
        // Moving the picture left or up shows more of its right or lower part, as dragging it would.
        assertTrue("moving left must reveal more of the right", zoomedAndMoved.focusX > CENTER)
        assertTrue("moving up must reveal more of the bottom", zoomedAndMoved.focusY > CENTER)
    }

    /** Zoom out and the opposite moves work through the visible controls too. */
    @Test fun controlsAloneZoomOutAndMoveTheOtherWay() {
        val opposite = show()
        repeat(2) { composeRule.onNodeWithTag("identity_crop.zoom_in").performClick() }
        composeRule.onNodeWithTag("identity_crop.zoom_out").performClick()
        composeRule.onNodeWithTag("identity_crop.move_right").performClick()
        composeRule.onNodeWithTag("identity_crop.move_down").performClick()
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        val back = requireNotNull(opposite.value) { "the surface must confirm a crop" }
        assertTrue("zoom out must undo one zoom-in step, zoom was ${back.zoom}", back.zoom in 1.01f..1.5f)
        assertTrue("moving right must reveal more of the left", back.focusX < CENTER)
        assertTrue("moving down must reveal more of the top", back.focusY < CENTER)
    }

    /** Each control stops at the clamp the gestures use and is disabled there, so no tap silently does nothing. */
    @Test fun controlsStopAtTheGestureClampAndAreDisabledThere() {
        val confirmed = show()
        // An untouched crop of a wide picture already shows its whole height at the widest zoom.
        listOf("identity_crop.zoom_out", "identity_crop.move_up", "identity_crop.move_down").forEach { tag ->
            composeRule.onNodeWithTag(tag).assertIsNotEnabled()
        }
        repeat(MOVES_PAST_EDGE) { composeRule.onNodeWithTag("identity_crop.move_left").performClick() }
        composeRule.onNodeWithTag("identity_crop.move_left").assertIsNotEnabled()
        composeRule.onNodeWithTag("identity_crop.move_right").assertIsEnabled()
        repeat(ZOOM_STEPS_PAST_MAX) { composeRule.onNodeWithTag("identity_crop.zoom_in").performClick() }
        composeRule.onNodeWithTag("identity_crop.zoom_in").assertIsNotEnabled()
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        val crop = requireNotNull(confirmed.value) { "the surface must confirm a crop" }
        assertEquals("zooming in must stop at the largest zoom", identityImageMaxZoom(SIZE), crop.zoom, TOLERANCE)
        val rect = crop.rectFor(SIZE)
        assertTrue("the crop must stay on the picture, was $rect", minOf(rect.left, rect.top, 1f - rect.bottom) >= 0f)
        assertEquals("moving left must stop at the right bound", RIGHT_BOUND_FOCUS, crop.focusX, TOLERANCE)
    }

    /** On a small picture the most Zoom in offers still publishes through Done, rather than failing to prepare. */
    @Test fun theLargestZoomOfferedOnASmallPicturePublishes() {
        val small = source(SMALL_EDGE, SMALL_EDGE)
        val confirmed = show(small)
        val zoomIn = composeRule.onNodeWithTag("identity_crop.zoom_in")
        var taps = 0
        while (SemanticsProperties.Disabled !in zoomIn.fetchSemanticsNode().config && taps < ZOOM_STEPS_PAST_MAX) {
            zoomIn.performClick()
            taps++
        }
        zoomIn.assertIsNotEnabled()
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        val crop = requireNotNull(confirmed.value) { "the surface must confirm a crop" }
        assertTrue("Zoom in must have zoomed before it stopped, after $taps taps", crop.zoom > 1f)
        val png = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, png)
        val draft = runBlocking { renderIdentityImageDraft(png.toByteArray(), crop, MediaQuality.Standard) }
        assertTrue("the largest offered crop must publish bytes", draft.plaintext.isNotEmpty())
    }

    /** TalkBack reads the crop area with its zoom and can take every available step from it without the buttons. */
    @Test fun cropAreaOffersTalkBackEveryAvailableStepAndAnnouncesMoves() {
        val accessibility = enableAccessibility()
        val confirmed = show()
        val area = composeRule.onNodeWithTag("identity_crop.canvas")
        area.assertContentDescriptionEquals(string(R.string.identity_crop_area))
        area.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, zoom(100)))
        val untouched =
            listOf(IdentityImageCropStep.ZoomIn, IdentityImageCropStep.MoveLeft, IdentityImageCropStep.MoveRight)
        assertEquals(untouched.map { string(it.label) }, areaActions().map { it.label })
        val zoomIn = areaAction(R.string.media_viewer_zoom_image)
        composeRule.runOnIdle { zoomIn.action() }
        area.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, zoom(125)))
        assertEquals(IdentityImageCropStep.entries.map { string(it.label) }, areaActions().map { it.label })
        val moveUp = areaAction(R.string.identity_crop_move_up)
        composeRule.runOnIdle { moveUp.action() }
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        val crop = requireNotNull(confirmed.value) { "the surface must confirm a crop" }
        assertEquals(1.25f, crop.zoom, TOLERANCE)
        assertTrue("moving the picture up must reveal more of its bottom", crop.focusY > CENTER)
        // The area's own zoom is heard through its state description, so only the move is announced.
        assertEquals(listOf(string(R.string.identity_crop_moved_up)), announcements(accessibility))
    }

    /** A move TalkBack offered before zooming out, taken once the picture already rests on that edge, does nothing. */
    @Test fun staleMoveAfterZoomingOutChangesAndAnnouncesNothing() {
        val accessibility = enableAccessibility()
        val confirmed = show()
        repeat(2) { composeRule.onNodeWithTag("identity_crop.zoom_in").performClick() }
        repeat(STALE_MOVES) { composeRule.onNodeWithTag("identity_crop.move_left").performClick() }
        val moveLeft = areaAction(R.string.identity_crop_move_left)
        repeat(2) { composeRule.onNodeWithTag("identity_crop.zoom_out").performClick() }
        composeRule.waitForIdle()
        val heard = announcements(accessibility).size
        composeRule.runOnIdle { moveLeft.action() }
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals("a step that moved nothing must not be announced", heard, announcements(accessibility).size)
        val crop = requireNotNull(confirmed.value) { "the surface must confirm a crop" }
        assertTrue("the focus must stay where zooming out left it, was ${crop.focusX}", crop.focusX > RIGHT_BOUND_FOCUS)
    }

    /** A button announces its result every time, even when it repeats, so each tap is confirmed. */
    @Test fun buttonsAnnounceEachResultEvenWhenItRepeats() {
        val accessibility = enableAccessibility()
        show()
        composeRule.onNodeWithTag("identity_crop.zoom_in").performClick()
        repeat(2) { composeRule.onNodeWithTag("identity_crop.move_left").performClick() }
        composeRule.onNodeWithTag("identity_crop.zoom_out").performClick()
        composeRule.waitForIdle()
        val movedLeft = string(R.string.identity_crop_moved_left)
        assertEquals(listOf(zoom(125), movedLeft, movedLeft, zoom(100)), announcements(accessibility))
    }

    /** Right to left at twice the font size, the moves keep on-screen order and every control keeps a 48 dp target. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w320dp-h640dp-mdpi", fontScale = 2f)
    fun controlsKeepOrderAndTargetsRightToLeftAtLargeFont() {
        show()
        val left = bounds("identity_crop.move_left")
        val right = bounds("identity_crop.move_right")
        assertTrue("move left must stay left of move right, was $left and $right", left.right <= right.left)
        val zoomOut = bounds("identity_crop.zoom_out")
        assertTrue("zoom out must lead the row from the right", zoomOut.left > bounds("identity_crop.zoom_in").left)
        (IdentityImageCropStep.entries.map { it.testTag } + "identity_crop.rotate").forEach { tag ->
            composeRule.onNodeWithTag(tag).assertIsDisplayed()
            val touch = composeRule.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot
            assertTrue("$tag must keep a 48 dp target, was $touch", minOf(touch.width, touch.height) >= MIN_TARGET)
        }
    }

    /** A window wider than tall puts the controls beside the crop, so the crop keeps the window's full height. */
    @Test
    @Config(qualifiers = "en-w640dp-h320dp-mdpi")
    fun wideWindowPutsTheControlsBesideTheCrop() {
        show()
        val crop = bounds("identity_crop.canvas")
        (IdentityImageCropStep.entries.map { it.testTag } + "identity_crop.rotate").forEach { tag ->
            composeRule.onNodeWithTag(tag).assertIsDisplayed()
            assertTrue("$tag must sit beside the crop", bounds(tag).left >= crop.right)
        }
        assertTrue("the crop must fill the height under the app bar, was $crop", crop.height >= WIDE_CROP_MIN)
    }

    /** A short, narrow split-screen window keeps the controls under the crop, which leaves the crop larger. */
    @Test
    @Config(qualifiers = "en-w320dp-h380dp-mdpi")
    fun shortNarrowWindowKeepsTheControlsUnderTheCrop() {
        show()
        val crop = bounds("identity_crop.canvas")
        (IdentityImageCropStep.entries.map { it.testTag } + "identity_crop.rotate").forEach { tag ->
            composeRule.onNodeWithTag(tag).assertIsDisplayed()
            assertTrue("$tag must sit under the crop", bounds(tag).top >= crop.bottom)
        }
        assertTrue("the crop must stay large enough to frame a face, was $crop", crop.width >= COMPACT_CROP_MIN)
    }

    /** Turning the picture is carried into the published crop. */
    @Test fun rotatingIsCarriedIntoThePublishedCrop() {
        val confirmed = show()
        composeRule.onNodeWithTag("identity_crop.rotate").performClick()
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(1, requireNotNull(confirmed.value).quarterTurnsClockwise)
    }

    /** Leaving by the close control publishes nothing. */
    @Test fun closingPublishesNothing() {
        val confirmed = show()
        composeRule.onNodeWithTag("identity_crop.canvas").performTouchInput { swipeRight() }
        composeRule.onNodeWithTag("identity_crop.cancel").performClick()
        composeRule.waitForIdle()
        assertTrue("the close must complete", confirmed.dismissed)
        assertNull("a cancelled crop must not publish", confirmed.value)
    }

    /** Retrying a failed save reopens the same crop instead of leaving a consumed invisible window. */
    @Test fun retryRevisionReopensTheSurfaceAndRetainsTheEditedCrop() {
        val bitmap = source()
        val preview = bitmap.asImageBitmap()
        val revision = mutableStateOf(0)
        val confirmed = mutableListOf<IdentityImageCrop>()
        composeRule.setUiOtherContent {
            IdentityImageCropDialog(
                preview = preview,
                sourceSize = EditorPixelSize(bitmap.width, bitmap.height),
                shape = IdentityImageCropShape.Circle,
                ownerKey = bitmap to revision.value,
                onDismiss = {},
                onConfirm = { confirmed += it },
            )
        }
        composeRule.onNodeWithTag("identity_crop.rotate").performClick()
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.runOnIdle { assertEquals(1, confirmed.single().quarterTurnsClockwise) }
        composeRule.onNodeWithTag("identity_crop.confirm").assertDoesNotExist()
        composeRule.runOnIdle { revision.value++ }
        composeRule.onNodeWithTag("identity_crop.confirm").performClick()
        composeRule.runOnIdle {
            assertEquals(2, confirmed.size)
            assertEquals(confirmed.first(), confirmed.last())
        }
    }

    /** Visible crop controls respond during the opening fade while duplicate taps during exit remain guarded. */
    @Test fun controlsRespondDuringOpeningFadeWhileExitStaysGuarded() {
        val bitmap = source()
        val confirmed = mutableListOf<IdentityImageCrop>()
        composeRule.mainClock.autoAdvance = false
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                IdentityImageCropDialog(
                    preview = bitmap.asImageBitmap(),
                    sourceSize = EditorPixelSize(bitmap.width, bitmap.height),
                    shape = IdentityImageCropShape.Circle,
                    onDismiss = {},
                    onConfirm = { confirmed += it },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.waitForIdle()
        // Mid-fade (48 ms into the 280 ms open): tapping Rotate and Done must work immediately.
        composeRule.onNodeWithTag("identity_crop.rotate").performTouchInput { click() }
        composeRule.onNodeWithTag("identity_crop.confirm").performTouchInput { click() }
        // During exit, follow-up taps on Rotate/Done must be ignored.
        composeRule.mainClock.advanceTimeBy(32)
        composeRule.onNodeWithTag("identity_crop.rotate").assertDoesNotExist()
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.runOnIdle {
            assertEquals("Done tapped during opening fade must confirm once", 1, confirmed.size)
            assertEquals("Rotate tapped during opening fade must apply", 1, confirmed.single().quarterTurnsClockwise)
        }
    }

    /** Renders the surface over [preview], a landscape source unless a test passes one, and captures its result. */
    private fun show(preview: Bitmap = source()): Captured {
        val captured = Captured()
        composeRule.setUiOtherContent {
            IdentityImageCropDialog(
                preview = preview.asImageBitmap(),
                sourceSize = EditorPixelSize(preview.width, preview.height),
                shape = IdentityImageCropShape.Circle,
                onDismiss = { captured.dismissed = true },
                onConfirm = { captured.value = it },
            )
        }
        return captured
    }

    /** Turns on accessibility so announcements reach the shadow accessibility manager, and returns it. */
    private fun enableAccessibility(): AccessibilityManager {
        val manager = context().getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
        return manager
    }

    /** The texts announced so far, in order. */
    private fun announcements(manager: AccessibilityManager): List<String> =
        shadowOf(manager)
            .sentAccessibilityEvents
            .filter { it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT }
            .map { it.text.joinToString() }

    /** The crop area's TalkBack actions. */
    private fun areaActions(): List<CustomAccessibilityAction> =
        composeRule.onNodeWithTag("identity_crop.canvas").fetchSemanticsNode().config[SemanticsActions.CustomActions]

    /** The crop area's TalkBack action named by [label]. */
    private fun areaAction(label: Int): CustomAccessibilityAction = areaActions().single { it.label == string(label) }

    /** A node's bounds in the dialog's window. */
    private fun bounds(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    /** The application context the dialog renders in. */
    private fun context(): Context = ApplicationProvider.getApplicationContext()

    /** The English text of string resource [id]. */
    private fun string(id: Int): String = context().getString(id)

    /** The zoom as the crop area states it. */
    private fun zoom(percent: Int): String = context().getString(R.string.media_viewer_image_scale, percent)

    /** A [width] by [height] picture, red on its left half and blue on its right. */
    private fun source(
        width: Int = SOURCE_WIDTH,
        height: Int = SOURCE_HEIGHT,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (x in 0 until width) {
            for (y in 0 until height) {
                bitmap.setPixel(x, y, if (x < width / 2) Color.RED else Color.BLUE)
            }
        }
        return bitmap
    }

    /** What the surface handed back, so a test can assert on it after the gesture. */
    private class Captured {
        var value: IdentityImageCrop? = null
        var dismissed: Boolean = false
    }

    private companion object {
        const val SOURCE_WIDTH = 240
        const val SOURCE_HEIGHT = 120

        /** A small square picture, where 8x would leave fewer than the 32 pixels the renderer publishes. */
        const val SMALL_EDGE = 128
        const val PNG_QUALITY = 100

        /** Half the square's width on a 2:1 source, which is as far left as a crop can sit. */
        const val LEFT_BOUND_FOCUS = 0.3f

        /** As far right as the crop of a 2:1 source sits at the widest zoom, half its width from the edge. */
        const val RIGHT_BOUND_FOCUS = 0.75f

        /** Where an untouched crop sits on either axis. */
        const val CENTER = 0.5f

        /** More moves than a 2:1 picture's crop needs to reach its edge, five tenths of the mask from the centre. */
        const val MOVES_PAST_EDGE = 8

        /** Moves that carry a crop zoomed in twice most of the way to its edge, past where a 100% crop could sit. */
        const val STALE_MOVES = 9

        /** The crop's side in a 320 by 380 window with the controls under it, less some room for the app bar. */
        const val COMPACT_CROP_MIN = 120f

        /** More zoom steps than reach the largest zoom, about ten. */
        const val ZOOM_STEPS_PAST_MAX = 12

        const val TOLERANCE = 0.0001f

        /** The smallest touch target, in pixels at mdpi. */
        const val MIN_TARGET = 48f

        /** The crop's side in a 640 by 320 window: its height less the app bar and the mask's padding. */
        const val WIDE_CROP_MIN = 200f

        val SIZE = EditorPixelSize(SOURCE_WIDTH, SOURCE_HEIGHT)
    }
}
