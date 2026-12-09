package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.AnimatedImageDrawable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.ViewerSvgRegion
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/** Real cold encrypted-cache bubble opens its actual fullscreen owner with original SVG bytes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatSvgBubbleViewerTest {
    @get:Rule val rule = createComposeRule()

    /**
     * Starts with a cold message bubble, opens its actual viewer, and observes a vector decode from the original
     * source.
     */
    @Test
    fun originalSvgColdBubbleTapReachesTheRealFullscreenVectorPage() {
        val fixture = MediaDownloadIntegrationFixture()
        val controller = svgController(fixture)
        val bytes =
            (
                """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24"><r""" +
                    """ect width="24" height="24" fill="red"/></svg>"""
            ).toByteArray()
        val ref = reference(0).copy(mediaType = "image/svg+xml", fileName = "synthetic-vector.svg", dim = "24x24")
        val vectors =
            java.util.concurrent.atomic
                .AtomicInteger()
        val transport = vectorTransport(vectors)
        IsolatedMediaDecoder.installTestTransport(transport)
        var opened by mutableStateOf<ConversationMediaViewerOpenRequest?>(null)
        try {
            fixture.disk.put(request(0).cacheKey(), bytes)
            fixture.reopenDisk()
            rule.setThemed {
                MediaImageBubble(
                    item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
                    reference = ref,
                    attachmentIndex = 0,
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = { opened = it },
                    mine = false,
                )
                opened?.let { request ->
                    ConversationMediaViewer(
                        controller,
                        fixture.state,
                        emptyList(),
                        request.messageIdHex,
                        request.attachments,
                        request.tappedAttachmentIndex,
                        request.sender,
                        request.recordedAt,
                        request.mine,
                        onDismiss = { opened = null },
                        imageBytes = { bytes },
                    )
                }
            }
            openBubbleAndAwaitVector(ref.fileName, vectors)
            assertOpenedVector({ opened }, fixture)
            val context = ApplicationProvider.getApplicationContext<Context>()
            rule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
            rule.runOnIdle { assertEquals(null, opened) }
        } finally {
            rule.runOnIdle { opened = null }
            tearDown(controller, fixture)
        }
    }

    /** Closing can leave the detail decode running; it must release the shared lane before teardown. */
    private fun tearDown(
        controller: ConversationController,
        fixture: MediaDownloadIntegrationFixture,
    ) {
        try {
            // Let Compose dispose the viewer first so no new detail work can take the lane after the probe.
            rule.waitForIdle()
            rule.awaitViewerImageWorkIdle()
        } finally {
            controller.onCleared()
            fixture.close()
            IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        }
    }

    private fun vectorTransport(vectors: java.util.concurrent.atomic.AtomicInteger): MediaDecodeTransport =
        object : MediaDecodeTransport by TestMediaDecodeTransport {
            override fun svgRegion(
                bytes: ByteArray,
                region: ViewerSvgRegion,
                edge: Int,
            ): android.graphics.Bitmap? {
                vectors.incrementAndGet()
                return TestMediaDecodeTransport.svgRegion(bytes, region, edge)
            }
        }

    /**
     * Checks the selected attachment MIME and confirms opening used existing bytes rather than starting another
     * download.
     */
    private fun assertOpenedVector(
        currentOpened: () -> ConversationMediaViewerOpenRequest?,
        fixture: MediaDownloadIntegrationFixture,
    ) {
        rule.runOnIdle {
            val opened = currentOpened()
            assertTrue(opened != null)
            assertEquals(
                "image/svg+xml",
                opened
                    ?.attachments
                    ?.single()
                    ?.value
                    ?.mediaType,
            )
            assertEquals(0, fixture.calls.size)
        }
    }

    private fun openBubbleAndAwaitVector(
        fileName: String,
        vectors: java.util.concurrent.atomic.AtomicInteger,
    ) {
        rule.waitUntil(10_000) {
            rule.onAllNodesWithContentDescription(fileName).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithContentDescription(fileName).assertIsDisplayed().performClick()
        rule.waitUntil(10_000) {
            rule.waitForIdle()
            vectors.get() >= 2
        }
        rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).assertIsDisplayed()
    }

    private fun svgController(fixture: MediaDownloadIntegrationFixture): ConversationController =
        ConversationController(
            fixture.state,
            conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
        )

    /**
     * Supplies valid SVG bytes under misleading media types and checks that positive source inspection selects
     * vector rendering.
     */
    @Test
    fun positivelyValidatedOriginalSvgRendersWhateverItsAdvertisedMime() =
        runTest {
            IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
            val source =
                (
                    """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24"><r""" +
                        """ect width="24" height="24" fill="red"/></svg>"""
                ).toByteArray()
            val result = decodeMessageAttachmentImage(source, "image/png", 128)
            assertTrue(result is DecodedAttachmentPresentation.Static)
            val bitmap = (result as DecodedAttachmentPresentation.Static).bitmap
            try {
                assertEquals(128, bitmap.width)
                assertEquals(android.graphics.Color.RED, bitmap.getPixel(64, 64))
            } finally {
                bitmap.recycle()
            }
        }

    /**
     * Counts alternate decoder calls after animation refusal to ensure rejected bytes are not reinterpreted by
     * another codec.
     */
    @Test
    fun refusedAnimationNeverFallsThroughToStillOrSvgCodec() =
        runTest {
            var stills = 0
            var vectors = 0
            val transport =
                object : MediaDecodeTransport by TestMediaDecodeTransport {
                    override fun decode(
                        bytes: ByteArray,
                        edge: Int,
                        oriented: Boolean,
                        operation: Int,
                    ): Bitmap? {
                        stills++
                        return null
                    }

                    /**
                     * Counts vector inspection attempts while refusing metadata so codec fallthrough remains
                     * observable.
                     */
                    override fun svgInspect(bytes: ByteArray): ImageInspection? {
                        vectors++
                        return null
                    }
                }
            IsolatedMediaDecoder.installTestTransport(transport)
            try {
                assertNull(decodeMessageAttachmentImage(twoFrameGif() + byteArrayOf(0), "image/svg+xml", 128))
                assertNull(decodeChatAttachmentStill(twoFrameGif() + byteArrayOf(0), 128))
                assertEquals(0, stills)
                assertEquals(0, vectors)
            } finally {
                IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
            }
        }

    /** Uses SVG MIME with unsafe or malformed bytes to prove the advertised type alone grants no renderer access. */
    @Test
    fun svgMimeDoesNotAdmitActiveOrMalformedSource() =
        runTest {
            IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
            val unsafe =
                (
                    """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24"><i""" +
                        """mage href="https://example.invalid/private"/></svg>"""
                ).toByteArray()
            assertNull(decodeMessageAttachmentImage(unsafe, "image/svg+xml", 128))
            assertNull(decodeMessageAttachmentImage("<svg>".toByteArray(), "image/svg+xml", 128))
        }

    @Test
    fun admittedGifKeepsFirstFrameUntilTheViewerCanAnimate() =
        runTest {
            val bytes = twoFrameGif()
            val still = decodeMessageAttachmentImage(bytes, "image/png", 128) as DecodedAttachmentPresentation.Static
            try {
                assertTrue(still.animationDeferred)
                val animated =
                    decodeMessageAttachmentImage(bytes, "image/png", 128, animationAllowed = true)
                        as DecodedAttachmentPresentation.Animated
                (animated.drawable as? AnimatedImageDrawable)?.stop()
            } finally {
                still.bitmap.recycle()
            }
        }

    @Test
    fun inlineGrantPromotesOnlyAnAdmittedAnimation() =
        runTest {
            val animation = decodeInlineAttachmentAnimation(twoFrameGif())
            try {
                assertTrue(animation is android.graphics.drawable.Animatable)
                org.junit.Assert.assertNull(decodeInlineAttachmentAnimation(twoFrameGif() + byteArrayOf(0)))
            } finally {
                (animation as? android.graphics.drawable.Animatable)?.stop()
                (animation as? java.io.Closeable)?.close()
            }
        }

    @Test
    fun staticPhotoNeverRequestsPromotionEvenWithMisleadingMime() =
        runTest {
            val source = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val bytes =
                try {
                    source.eraseColor(Color.RED)
                    ByteArrayOutputStream().also { source.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                } finally {
                    source.recycle()
                }
            val photo =
                decodeMessageAttachmentImage(bytes, "image/gif", 128, animationAllowed = true)
                    as DecodedAttachmentPresentation.Static
            try {
                assertFalse(photo.animationDeferred)
            } finally {
                photo.bitmap.recycle()
            }
        }
}
