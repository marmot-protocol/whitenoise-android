package dev.ipf.whitenoise.android.ui.screenshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.media.editor.NormalizedPoint
import dev.ipf.whitenoise.android.media.editor.NormalizedRect
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoEditorSourceInfo
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoCropPreset
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorScreen
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorStateHolder
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorTool
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoStrokeWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class PhotoEditorScreenshotTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun budgetRefusalLight() = captureBudgetRefusal(dark = false, suffix = "light")

    @Test fun tightLargePhotoCropLight() = captureLargeCrop(dark = false, suffix = "light")

    @Test fun photoFirstLight() = capturePhotoFirst("light")

    @Test fun photoFirstDark() = capturePhotoFirst("dark")

    @Test fun photoFirstAmoled() = capturePhotoFirst("amoled")

    @Test fun photoFirstDrawOptions() = capturePhotoFirst("amoled", draw = true)

    /** The photo-first editor on AMOLED, right to left at double font scale. */
    @Test fun photoFirstRtlLargeText() = capturePhotoFirst("amoled", rtl = true, fontScale = 2f)

    @Test fun photoFirstWide() = capturePhotoFirst("amoled", photoHeight = 135)

    private fun capturePhotoFirst(
        theme: String,
        draw: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        photoHeight: Int = 320,
    ) {
        val suffix =
            when {
                draw -> "draw"
                rtl -> "rtl_large"
                photoHeight == 240 -> "square"
                photoHeight == 135 -> "wide"
                else -> "crop"
            }
        val look = ShotsLook(darkTheme = theme != "light", amoled = theme == "amoled", fontScale = fontScale, rtl = rtl)
        withEditor(
            EditorFixture(look = look, photoHeight = photoHeight),
            prepare = { holder ->
                if (draw) {
                    // A drawn stroke at Original quality also captures the persistent High-encoding note.
                    holder.selectQuality(MediaQuality.Original)
                    holder.selectTool(PhotoEditorTool.Draw)
                    holder.commitStroke(listOf(NormalizedPoint(0.2f, 0.2f), NormalizedPoint(0.8f, 0.6f)))
                }
            },
        ) {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/photo_editor_${theme}_$suffix.png")
        }
    }

    private fun captureLargeCrop(
        dark: Boolean,
        suffix: String,
    ) = withEditor(
        EditorFixture(
            look = ShotsLook(darkTheme = dark),
            quality = MediaQuality.High,
            recipe = PhotoEditRecipe(crop = NormalizedRect(0.1f, 0.1f, 0.2f, 0.3f)),
            sourceSize = EditorPixelSize(12000, 9000),
            mediaType = "image/jpeg",
        ),
    ) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/photo_editor_large_region_crop_$suffix.png")
    }

    private fun captureBudgetRefusal(
        dark: Boolean,
        suffix: String,
    ) = withEditor(
        EditorFixture(look = ShotsLook(darkTheme = dark), quality = MediaQuality.High),
        prepare = {
            it.beginSaving()
            it.finishSaving(context.getString(R.string.photo_editor_budget_exceeded))
        },
    ) {
        composeRule.onNodeWithText(context.getString(R.string.photo_editor_budget_exceeded)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/photo_editor_budget_refusal_$suffix.png")
    }

    @Test fun photoEditorSquareCrop() =
        withEditor(EditorFixture(look = ShotsLook.Dark)) { holder ->
            composeRule.onRoot().captureRoboImage("src/test/snapshots/photo_editor_overview.png")
            // Visual snapshots use settled state; synthetic clicks can leave runner-dependent press ripples.
            composeRule.runOnIdle { holder.selectCropPreset(PhotoCropPreset.Square) }
            composeRule.waitForIdle()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/photo_editor_square_crop.png")
            composeRule.runOnIdle { holder.selectTool(PhotoEditorTool.Draw) }
            composeRule.waitForIdle()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/photo_editor_cropped_draw.png")
        }

    /** Narrow short window keeps canvas and scrollable commands reachable. */
    @Test
    @Config(qualifiers = "w240dp-h320dp-mdpi")
    fun narrowShortWindowKeepsCanvasAndScrollableCommandsReachable() =
        withEditor { holder ->
            val canvas =
                composeRule
                    .onNodeWithContentDescription(
                        context.getString(R.string.photo_editor_image_description),
                    ).fetchSemanticsNode()
                    .boundsInRoot
            assertTrue(canvas.width > 0f && canvas.height > 0f)
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.photo_editor_draw))
                .assertIsDisplayed()
                .performClick()
            assertEquals(PhotoEditorTool.Draw, holder.state.activeTool)
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.photo_editor_width_extra_large))
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            assertEquals(PhotoStrokeWidth.ExtraLarge, holder.state.strokeWidth)
        }

    @Test
    @Config(qualifiers = "w840dp-h400dp-mdpi")
    fun lightLandscapeRetainsLabeledToolsAndNativeHistory() = checkLandscapeHistory("photo_editor_light_landscape")

    /** Short landscape keeps all four tools above independently scrolling options. */
    @Test
    @Config(qualifiers = "w640dp-h300dp-mdpi")
    fun shortLandscapeKeepsAllToolsVisible() = checkLandscapeHistory("photo_editor_short_landscape")

    private fun checkLandscapeHistory(name: String) =
        withEditor { holder ->
            composeRule.onNodeWithText(context.getString(R.string.photo_editor_title)).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(context.getString(R.string.save)).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(context.getString(R.string.photo_editor_draw)).performClick()
            assertEquals(PhotoEditorTool.Draw, holder.state.activeTool)
            composeRule.onNodeWithContentDescription(context.getString(R.string.photo_editor_crop)).performClick()
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.photo_editor_rotate_clockwise))
                .performClick()
            assertEquals(1, holder.state.recipe.quarterTurnsClockwise)
            composeRule.onNodeWithContentDescription(context.getString(R.string.photo_editor_undo)).performClick()
            assertEquals(PhotoEditRecipe.Original, holder.state.recipe)
            composeRule.waitForIdle()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        }

    private data class EditorFixture(
        val look: ShotsLook = ShotsLook.Light,
        val quality: MediaQuality = MediaQuality.Standard,
        val recipe: PhotoEditRecipe = PhotoEditRecipe.Original,
        val photoHeight: Int = 180,
        val sourceSize: EditorPixelSize? = null,
        val mediaType: String = "image/png",
    )

    /** Shows the editor over a fresh source bitmap, runs [body] on its holder and recycles the bitmap. */
    private fun withEditor(
        fixture: EditorFixture = EditorFixture(),
        prepare: (PhotoEditorStateHolder) -> Unit = {},
        body: (PhotoEditorStateHolder) -> Unit,
    ) {
        val bitmap = editorSourceBitmap(height = fixture.photoHeight)
        val size = fixture.sourceSize ?: EditorPixelSize(bitmap.width, bitmap.height)
        val holder = PhotoEditorStateHolder(fixture.recipe, fixture.quality, size)
        prepare(holder)
        try {
            composeRule.setScaledContent(fixture.look) {
                PhotoEditorScreen(
                    previewBitmap = bitmap,
                    sourceInfo = PhotoEditorSourceInfo(size, size, 1, fixture.mediaType, false),
                    stateHolder = holder,
                    onCancel = {},
                    onSave = { _, _ -> },
                )
            }
            body(holder)
        } finally {
            bitmap.recycle()
        }
    }

    private fun editorSourceBitmap(height: Int = 180): Bitmap {
        val bitmap = Bitmap.createBitmap(240, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.rgb(32, 71, 111)
        canvas.drawRect(0f, 0f, 240f, height.toFloat(), paint)
        paint.color = Color.rgb(226, 172, 84)
        canvas.drawCircle(186f, 48f, 34f, paint)
        paint.color = Color.rgb(53, 126, 82)
        canvas.drawRect(0f, height * (118f / 180f), 240f, height.toFloat(), paint)
        paint.color = Color.rgb(224, 235, 242)
        canvas.drawRect(20f, height * (82f / 180f), 112f, height * (132f / 180f), paint)
        return bitmap
    }
}
