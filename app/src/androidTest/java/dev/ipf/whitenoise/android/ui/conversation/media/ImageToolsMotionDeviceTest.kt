package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.test.core.app.ActivityScenario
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
import dev.ipf.whitenoise.android.media.IdentityImageCropShape
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoEditorSourceInfo
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.ui.common.IdentityImageCropDialog
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorDialog
import dev.ipf.whitenoise.android.ui.conversation.media.editor.PhotoEditorStateHolder
import dev.ipf.whitenoise.android.ui.profile.AvatarFullScreenViewer
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.junit.runner.RunWith

/** Real-time pinch, crop and edit on synthetic pixels. No profile, file or camera access. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ImageToolsMotionDeviceTest {
    /** Run each dialog from the same window and verify its exit before opening the next one. */
    @Test
    fun avatarCropAndPhotoEditorReturnToTheSameHost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val context = instrumentation.targetContext
        val rotate = By.desc(context.getString(R.string.photo_editor_rotate_clockwise))
        ActivityScenario.launch(BackOptInFixtureActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.enableEdgeToEdge()
                activity.setContent { WhiteNoiseTheme(darkTheme = true, amoled = true) { ImageTools() } }
            }
            device.settled(By.text("Avatar")).click()
            val image = device.settled(By.desc("Striped avatar")).visibleBounds
            val x = image.exactCenterX() + image.width() * 0.05f
            injectViewerPinch(x, image.exactCenterY(), image.width() * 0.06f, image.width() * 0.16f)
            SystemClock.sleep(650)
            device.pressBack()
            device.settled(By.text("Crop image")).click()
            device.settled(rotate).click()
            device.settled(By.desc(context.getString(R.string.close))).click()
            device.settled(By.text("Edit image")).click()
            device.settled(rotate).click()
            device.settled(By.desc(context.getString(R.string.photo_editor_draw))).click()
            SystemClock.sleep(650)
            device.pressBack()
            device.settled(By.text(context.getString(R.string.photo_editor_discard))).click()
            device.settled(By.text("Avatar"))
        }
    }

    /** Page both ways across the actual staged attachment strip and close without sending. */
    @Test
    fun selectDistantPreviewThenReturnToFirstImage() =
        runAndroidComposeUiTest<BackOptInFixtureActivity> {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val device = UiDevice.getInstance(instrumentation)
            val context = instrumentation.targetContext
            val providerPackage = instrumentation.context.packageName
            val frames =
                List(4) { index ->
                    val uri = GeneratedDocumentProvider.uri(providerPackage, 256, "frame-$index.png")
                    PendingMediaSlot("frame-$index", uri)
                }
            val photos = frames.mapIndexed { index, slot -> slot.id to preparedFrame(index) }.toMap()
            runOnUiThread { requireNotNull(activity).enableEdgeToEdge() }
            setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    var visible by remember { mutableStateOf(false) }
                    Column(Modifier.safeDrawingPadding()) {
                        Button(onClick = { visible = true }) { Text("Review photos") }
                    }
                    if (visible) {
                        MediaPreviewScreen(
                            mediaSlots = frames,
                            documentUris = emptyList(),
                            chatTitle = null,
                            onDismiss = { visible = false },
                            onSend = { _, _ -> error("Unexpected send") },
                            onRemoveAt = {},
                            onRemoveDocumentAt = {},
                            onAddPhotos = {},
                            onAddDocuments = {},
                            preparedPhotoPreviews = photos,
                            previewOnly = true,
                        )
                    }
                }
            }
            device.settled(By.text("Review photos")).click()
            holdPreparedFrame(device, 0)
            for (page in listOf(3, 0)) {
                val badge = context.getString(R.string.media_preview_position_badge, page + 1)
                device.settled(By.descContains(badge)).click()
                holdPreparedFrame(device, page)
            }
            device.settled(By.desc(context.getString(R.string.cancel_media_changes))).click()
            waitForIdle()
            device.settled(By.text("Review photos"))
        }

    /** Check the page-specific inclusion control and a full-size image, excluding thumbnails and error cards. */
    private fun ComposeUiTest.holdPreparedFrame(
        device: UiDevice,
        page: Int,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val onPage = hasAnyAncestor(hasTestTag("conversation.media.preview.image.$page"))
        val photo = hasContentDescription(context.getString(R.string.reply_media_photo))
        val inclusion = onPage and hasTestTag("conversation.media.inclusion.target") and photo
        val prepared = onPage and hasContentDescription(context.getString(R.string.photo_editor_prepared))
        val minWidth = minOf(device.displayWidth, device.displayHeight) / 2
        waitUntil(timeoutMillis = 10_000) {
            val frame = onAllNodes(prepared).fetchSemanticsNodes().singleOrNull()
            frame != null && frame.boundsInWindow.width > minWidth
        }
        onNode(inclusion).assertIsDisplayed()
        onNode(prepared).assertIsDisplayed()
        SystemClock.sleep(650)
    }

    /** The static landmark and changing page number identify restored pages and any missing intermediate images. */
    private fun preparedFrame(index: Int): PreparedPhotoPreview {
        val bitmap = motionLandmarks()
        try {
            val label =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.WHITE
                    textSize = 72f
                }
            Canvas(bitmap).drawText((index + 1).toString(), 40f + 110f * index, 110f, label)
            val bytes = java.io.ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            return PreparedPhotoPreview("frame-$index", bytes.toByteArray())
        } finally {
            bitmap.recycle()
        }
    }

    /** Keep a short still interval between physical actions without advancing a test clock. */
    private fun UiDevice.settled(
        selector: BySelector,
        timeoutMs: Long = 5_000L,
    ): UiObject2 {
        val node = checkNotNull(wait(Until.findObject(selector), timeoutMs)) { "Missing $selector" }
        SystemClock.sleep(650)
        return node
    }
}

/** Show the production dialogs with local dismissal and no persistence callbacks. */
@Composable
@Suppress("FunctionNaming")
private fun ImageTools() {
    val bitmap = remember { motionLandmarks() }
    val image = remember { bitmap.asImageBitmap() }
    val size = EditorPixelSize(bitmap.width, bitmap.height)
    var active by remember { mutableStateOf<String?>(null) }
    val close = { active = null }
    Column(Modifier.safeDrawingPadding()) {
        for (tool in listOf("Avatar", "Crop image", "Edit image")) {
            Button(onClick = { active = tool }) { Text(tool) }
        }
    }
    when (active) {
        "Avatar" -> AvatarFullScreenViewer("Striped avatar", "stripes", picture = image, onDismiss = close)
        "Crop image" ->
            IdentityImageCropDialog(
                preview = image,
                sourceSize = size,
                shape = IdentityImageCropShape.Circle,
                onDismiss = close,
                onConfirm = { error("Unexpected crop confirmation") },
            )
        "Edit image" ->
            PhotoEditorDialog(
                previewBitmap = bitmap,
                sourceInfo = PhotoEditorSourceInfo(size, size, 1, "image/png", false),
                stateHolder =
                    remember {
                        PhotoEditorStateHolder(PhotoEditRecipe.Original, MediaQuality.Standard, size)
                    },
                onCancel = close,
                onSave = { _, _, _ -> error("Unexpected save") },
            )
    }
}

/** Uneven stripes and an off-center circle make scale, rotation and pan visible on every frame. */
internal fun motionLandmarks(): Bitmap {
    val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    canvas.drawColor(0xff174466.toInt())
    paint.color = 0xff70d6b7.toInt()
    for (x in 0 until 512 step 48) {
        canvas.drawRect(x.toFloat(), 0f, x + 7f + x / 24f, 512f, paint)
    }
    paint.color = 0xffffbb51.toInt()
    canvas.drawCircle(218f, 281f, 64f, paint)
    return bitmap
}
