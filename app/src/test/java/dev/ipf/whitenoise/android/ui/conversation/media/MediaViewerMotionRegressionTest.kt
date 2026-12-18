package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.LocalConversationMotionEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/** Regression coverage for thumbnail travel isolation (M15) and cropped-image landing blend (M14). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h640dp-mdpi")
class MediaViewerMotionRegressionTest {
    @get:Rule val composeRule = createComposeRule()

    private var travelProgress: () -> Float = { 0f }

    /** Checking travel status for an unrelated id never evaluates the active predicate or reads progress. */
    @Test
    fun unrelatedAttachmentIdDoesNotObserveTravelProgress() {
        val registry = MediaViewerThumbnailRegistry()
        val activeId = ConversationMediaViewerAttachmentId("msg-active", 0)
        val bystanderId = ConversationMediaViewerAttachmentId("msg-bystander", 0)
        var progress by mutableFloatStateOf(0.25f)
        var predicateEvaluations = 0
        registry.bindActiveTravel(activeId) {
            predicateEvaluations++
            progress < 1f
        }
        val bystanderReads = mutableSetOf<Any>()
        val bystanderTraveling =
            Snapshot.observe(readObserver = { bystanderReads += it }) {
                registry.isTraveling(bystanderId)
            }
        assertFalse(bystanderTraveling)
        assertEquals("unrelated id must not invoke active travel predicate", 0, predicateEvaluations)
        assertTrue("unrelated id must not subscribe to travel progress", bystanderReads.isEmpty())
        assertTrue(registry.isTraveling(activeId))
        progress = 1f
        assertFalse(registry.isTraveling(activeId))
    }

    /** Unrelated mounted thumbnails do not re-record their graphics layer while another attachment travels. */
    @Test
    fun unrelatedMountedThumbnailDoesNotRedrawDuringMotion() {
        val registry = MediaViewerThumbnailRegistry()
        val activeId = ConversationMediaViewerAttachmentId("msg-active", 0)
        val bystanderId = ConversationMediaViewerAttachmentId("msg-bystander", 0)
        val bystanderDraws = AtomicInteger()
        val open = mutableStateOf(false)
        mountTwoThumbnailHost(registry, activeId, bystanderId, bystanderDraws, open)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()
        val drawsBeforeOpen = bystanderDraws.get()
        assertTrue("bystander thumbnail drew once initially", drawsBeforeOpen >= 1)

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread {
            open.value = true
            Snapshot.sendApplyNotifications()
        }
        repeat(20) {
            composeRule.mainClock.advanceTimeBy(16)
            composeRule.waitForIdle()
            composeRule.onRoot().captureToImage()
        }
        assertEquals(
            "unrelated mounted thumbnail must not re-record during another image's travel",
            drawsBeforeOpen,
            bystanderDraws.get(),
        )
    }

    /** Cropped thumbnails crossfade to the fitted viewer image near landing instead of snapping at progress 1. */
    @Test
    fun croppedStillImageCrossfadesToFittedViewerNearLanding() {
        assertTrue(mediaViewerAspectRatioDiffers(Size(144f, 104f), 16f / 9f))
        assertFalse(mediaViewerAspectRatioDiffers(Size(144f, 81f), 16f / 9f))
        assertEquals(1f, mediaViewerThumbnailBlendAlpha(0.85f), 0.001f)
        assertEquals(0.5f, mediaViewerThumbnailBlendAlpha(0.925f), 0.001f)
        assertEquals(0f, mediaViewerThumbnailBlendAlpha(1f), 0.001f)

        val croppedBlendPixel = sampleLateTravelPixel(thumbnailSize = Size(144f, 104f))
        assertTrue(
            "cropped still image should already reveal the fitted blue viewer body near landing: $croppedBlendPixel",
            croppedBlendPixel.blue > 0.4f && croppedBlendPixel.red in 0.05f..0.6f,
        )
    }

    /** Aspect-matched thumbnails keep the opaque fast path without blending near landing. */
    @Test
    fun aspectMatchedStillImageStaysOpaqueWithoutBlendingNearLanding() {
        val matchedPixel = sampleLateTravelPixel(thumbnailSize = Size(144f, 81f))
        assertTrue(
            "aspect-matched still image should stay opaque thumbnail until settle: $matchedPixel",
            matchedPixel.red > 0.95f && matchedPixel.blue < 0.05f,
        )
    }

    private fun mountTwoThumbnailHost(
        registry: MediaViewerThumbnailRegistry,
        activeId: ConversationMediaViewerAttachmentId,
        bystanderId: ConversationMediaViewerAttachmentId,
        bystanderDraws: AtomicInteger,
        open: MutableState<Boolean>,
    ) {
        composeRule.mainClock.autoAdvance = true
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides true,
                    LocalConversationMotionEnabled provides true,
                ) {
                    Box(Modifier.fillMaxSize()) {
                        MediaViewerThumbnailHost(registry) {
                            Canvas(
                                Modifier
                                    .offset(16.dp, 24.dp)
                                    .size(120.dp, 80.dp)
                                    .mediaViewerThumbnail(activeId.messageIdHex, activeId.attachmentIndex, 0uL),
                            ) { drawRect(Color.Red) }
                            Canvas(
                                Modifier
                                    .offset(160.dp, 24.dp)
                                    .size(120.dp, 80.dp)
                                    .mediaViewerThumbnail(bystanderId.messageIdHex, bystanderId.attachmentIndex, 0uL)
                                    .drawWithContent {
                                        bystanderDraws.incrementAndGet()
                                        drawContent()
                                    },
                            ) { drawRect(Color.Green) }
                        }
                        Box(Modifier.fillMaxSize()) {
                            if (open.value) {
                                MediaViewerMotion(
                                    registry = registry,
                                    opening = activeId,
                                    selected = activeId,
                                    closing = false,
                                    attachmentAspectRatio = 1.5f,
                                    onClosed = { open.value = false },
                                ) { bodyModifier ->
                                    Box(bodyModifier.fillMaxSize()) {
                                        Canvas(Modifier.fillMaxSize()) { drawRect(Color.Blue) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** Sample the red thumbnail over the blue viewer while a cropped source is midway through its landing blend. */
    private fun sampleLateTravelPixel(thumbnailSize: Size): Color {
        val registry = MediaViewerThumbnailRegistry()
        val id = ConversationMediaViewerAttachmentId("crop-blend", 0)
        val open = mutableStateOf(false)
        mountBlendFixture(registry, id, thumbnailSize, open)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread {
            open.value = true
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureToImage()
        composeRule.mainClock.advanceTimeUntil(timeoutMillis = 500) { travelProgress() >= 0.92f }
        composeRule.waitForIdle()
        val progress = travelProgress()
        assertTrue("sample must be inside the landing blend: $progress", progress in 0.92f..0.97f)
        val body = composeRule.onNodeWithTag(MEDIA_VIEWER_CONTENT_TAG).fetchSemanticsNode().boundsInRoot
        val pixels = composeRule.onRoot().captureToImage().toPixelMap()
        return pixels[body.center.x.toInt(), body.center.y.toInt()]
    }

    private fun mountBlendFixture(
        registry: MediaViewerThumbnailRegistry,
        id: ConversationMediaViewerAttachmentId,
        thumbnailSize: Size,
        open: MutableState<Boolean>,
    ) {
        val bluePainter =
            object : Painter() {
                override val intrinsicSize = Size(144f, 81f)

                override fun DrawScope.onDraw() = drawRect(Color.Blue)
            }
        composeRule.mainClock.autoAdvance = true
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides true,
                    LocalConversationMotionEnabled provides true,
                ) {
                    Box(Modifier.fillMaxSize()) {
                        MediaViewerThumbnailHost(registry) {
                            Canvas(
                                Modifier
                                    .offset(24.dp, 24.dp)
                                    .size(thumbnailSize.width.dp, thumbnailSize.height.dp)
                                    .mediaViewerThumbnail(id.messageIdHex, id.attachmentIndex, 0uL),
                            ) { drawRect(Color.Red) }
                        }
                        if (open.value) {
                            MediaViewerMotion(
                                registry = registry,
                                opening = id,
                                selected = id,
                                closing = false,
                                attachmentAspectRatio = 16f / 9f,
                                onClosed = { open.value = false },
                            ) { bodyModifier ->
                                travelProgress = LocalMediaViewerTravelProgress.current
                                Box(bodyModifier.fillMaxSize().testTag(MEDIA_VIEWER_CONTENT_TAG)) {
                                    Image(bluePainter, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
