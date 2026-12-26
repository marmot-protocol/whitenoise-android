package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.UserManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentRecoveryBlobServer
import dev.ipf.whitenoise.android.media.FixtureSession
import dev.ipf.whitenoise.android.media.MediaLifecycleAttachmentProbe
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.RestartAttachmentRetentionProbe
import dev.ipf.whitenoise.android.media.sandbox.AnimationSessionControl
import dev.ipf.whitenoise.android.media.sandbox.IsolatedAnimationDrawable
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.setEphemeralPlaybackAppBackgrounded
import dev.ipf.whitenoise.android.media.thumbnailDecodeMaxEdge
import dev.ipf.whitenoise.android.state.AttachmentOpenDestination
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import dev.ipf.whitenoise.android.state.nativeTarget
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val FIXTURE_PACKAGES =
    setOf("dev.ipf.whitenoise.android.medialatency", "dev.ipf.whitenoise.android.dev.pr6462")
private const val MANAGED_PACKAGE = "dev.ipf.whitenoise.android.preview.pr900000"
private const val WAIT_MS = 20_000L
private const val SETTLE_MS = 1_500L

/** MED-099 on a generated chat. Count actual body requests at the loopback server, including failed attempts. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class HeldGifRetryDeviceTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val decoder = DelayedGifDecoder()
    private val explicitDemands = AtomicInteger()
    private var focused by mutableStateOf(true)
    private var large by mutableStateOf(false)
    private var shown by mutableStateOf(true)
    private lateinit var session: FixtureSession
    private lateinit var request: AttachmentTransferRequest
    private lateinit var controller: ConversationController
    private lateinit var state: WhiteNoiseAppState
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val retry get() = context.getString(R.string.media_tap_to_retry)

    /** Grow the album tile while the row and its tap history remain mounted. */
    @Test
    fun growingAlbumTileDoesNotDownloadAgain() = verifyRetry(album = true)

    /** Change the display density under the single image without changing system settings. */
    @Test
    fun largerDisplaySizeDoesNotDownloadAgain() = verifyRetry(album = false)

    /** Each invocation needs its own app process and fixture services. */
    private fun verifyRetry(album: Boolean) =
        runBlocking {
            if (context.packageName == MANAGED_PACKAGE) {
                assumeTrue(!context.getSystemService(UserManager::class.java).isSystemUser)
            } else {
                assumeTrue(InstrumentationRegistry.getArguments().getString("allowControlledAttachmentProbe") == "true")
                check(context.packageName in FIXTURE_PACKAGES)
            }
            MarmotAndroid.initialize(context)
            val size = twoFrameGif().size
            val server = AttachmentRecoveryBlobServer(size, interruptFirstBody = false, holdFirstBody = true)
            server.use { blob ->
                LoopbackNostrRelay(advertisedMaxLimit = 1000).use { relay ->
                    runFixture(album, blob, listOf(relay.url))
                }
            }
        }

    /** The generated receiver uses the real MDK runtime, with a counter at its explicit demand boundary. */
    private suspend fun runFixture(
        album: Boolean,
        blob: AttachmentRecoveryBlobServer,
        relays: List<String>,
    ) {
        val root = RestartAttachmentRetentionProbe.createRoot(context, null, null)
        val marmot = FixtureSession.openMarmot(root, relays, blob.port)
        session = FixtureSession(context, root, marmot, relays, blob.port, countedRuntime(marmot))
        try {
            marmot.start()
            val reference = receiveGif()
            setEphemeralPlaybackAppBackgrounded(false)
            IsolatedMediaDecoder.installTestTransport(decoder)
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            mount(reference, album)
            exerciseRetry(blob)
        } finally {
            blob.releaseFirstBody()
            decoder.allowPicture.countDown()
            try {
                rule.runOnIdle {
                    shown = false
                    rule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                rule.waitForIdle()
            } finally {
                IsolatedMediaDecoder.install(context)
                session.close(preserve = false)
            }
        }
    }

    /** Count only completed explicit demands for this receiver and GIF. All calls still reach MDK. */
    private fun countedRuntime(runtime: MarmotInterface) =
        object : MarmotInterface by runtime {
            /** Ignore requests for unrelated attachments and automatic or terminal retry work. */
            override suspend fun requestExplicitAttachment(
                accountRef: String,
                groupIdHex: String,
                target: AttachmentLocalTargetFfi,
            ): String? {
                val result = runtime.requestExplicitAttachment(accountRef, groupIdHex, target)
                val receiver = accountRef == request.accountRef && groupIdHex == request.groupIdHex
                if (receiver && target == request.nativeTarget()?.toFfi()) {
                    explicitDemands.incrementAndGet()
                }
                return result
            }
        }

    /** Upload once as the sender, then use the receiver's published attachment with automatic downloads off. */
    private suspend fun receiveGif(): MediaAttachmentReferenceFfi {
        val peers = session.createPeers()
        val gif = MediaUploadAttachmentRequestFfi("held.gif", "image/gif", twoFrameGif(), "1x1", null)
        val uploaded =
            session.marmot.uploadMedia(
                peers.sender.label,
                peers.group,
                MediaUploadRequestFfi(listOf(gif), null, true, "http://127.0.0.1:${session.blobPort}"),
            )
        checkNotNull(uploaded.sent)
        val reference = uploaded.attachments.single().reference
        session.marmot.catchUpAccounts()
        request =
            MediaLifecycleAttachmentProbe
                .projectRequests(session.marmot, peers.receiver, peers.group, listOf(reference))
                .single()
        val receiver = TileFixtureSupport.receiverController(session, request)
        state = receiver.first
        controller = receiver.second
        return reference
    }

    /** Keep only the decoded still. The first visible Retry must come from the production missing-file path. */
    private fun mount(
        reference: MediaAttachmentReferenceFfi,
        album: Boolean,
    ) {
        val message = request.messageIdHex
        rule.runOnIdle {
            state.setAppInForeground(true)
            state.setActiveConversationFromUi(request.accountRef, request.groupIdHex)
            state.attachmentOpens.setDestination(AttachmentOpenDestination(request.accountRef, request.groupIdHex, 1L))
            controller.cacheDecodedStill(
                message,
                0,
                DecodedAttachmentPresentation.Static(decoder.pixels(), animationDeferred = true),
                MediaPipeline.THUMBNAIL_MAX_EDGE_PX,
                AttachmentBodyFence.capture(request.accountRef),
            )
        }
        val window =
            object : WindowInfo {
                override val isWindowFocused get() = focused
            }
        val item = TileFixtureSupport.timelineMessage(request, reference, sent = false)
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides true,
                    LocalWindowInfo provides window,
                    LocalDensity provides Density(if (!album && large) 2f else 1f),
                ) {
                    if (shown) {
                        if (album) {
                            MediaImageGridTile(
                                message,
                                0,
                                reference,
                                controller,
                                state,
                                false,
                                {},
                                0,
                                Modifier.size(if (large) 320.dp else 160.dp),
                            )
                        } else {
                            MediaImageBubble(item, reference, 0, controller, state, {}, false)
                        }
                    }
                }
            }
        }
    }

    /** Finish the transfer before returning pixels, then remove both native and host bytes while playback is paused. */
    private suspend fun exerciseRetry(blob: AttachmentRecoveryBlobServer) {
        awaitRetry()
        assertEquals(0, blob.requests.size)
        assertEquals(0, explicitDemands.get())
        val revision = rule.runOnIdle { state.attachmentOpens.revision }
        rule.onNodeWithContentDescription(retry).assertIsDisplayed().performClick()
        // The tap starts the GET. The tile must also demand the missing file before the server returns any bytes.
        rule.waitUntil(WAIT_MS) {
            blob.requests.size == 1 &&
                explicitDemands.get() >= 2 &&
                rule.runOnIdle { state.attachmentOpens.revision > revision }
        }
        rule.waitForIdle()
        assertEquals(1L, decoder.pictureRequested.count)
        blob.releaseFirstBody()
        rule.waitUntil(WAIT_MS) {
            decoder.pictureRequested.count == 0L &&
                rule.runOnIdle {
                    state.attachmentOpens.revision > revision &&
                        !controller.hasAttachmentDownloadIntent(request.messageIdHex, 0)
                }
        }
        decoder.allowPicture.countDown()
        rule.waitUntil(WAIT_MS) { decoder.playing.get() }
        assertEquals(1, blob.requests.size)
        rule.runOnIdle { focused = false }
        rule.waitUntil(WAIT_MS) { !decoder.playing.get() }
        check(session.marmot.removeChatAttachments(request.accountRef, request.groupIdHex) > 0uL)
        controller.evictCachedAttachment(request.messageIdHex, 0)
        rule.runOnIdle { focused = true }
        awaitRetry()
        val image = rule.onNodeWithContentDescription("held.gif")
        // Resize before rotating, while the composition still has the same tap history.
        val served = explicitDemands.get()
        val oldEdge = decodeEdge(image.fetchSemanticsNode().size)
        rule.runOnIdle { large = true }
        rule.waitUntil(WAIT_MS) { decodeEdge(image.fetchSemanticsNode().size) > oldEdge }
        delay(SETTLE_MS)
        assertEquals("Resize must not reuse Retry", 1, blob.requests.size)
        assertEquals("Resize must not demand the file again", served, explicitDemands.get())
        awaitRetry()
        rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
        image.assertIsDisplayed()
        awaitRetry()
        rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
        awaitRetry()
        delay(SETTLE_MS)
        assertEquals("Rotation must not reuse Retry", 1, blob.requests.size)
        image.assertIsDisplayed()
        rule.onAllNodesWithContentDescription(retry).assertCountEquals(1)
    }

    /** Use the production bucket calculation with the square GIF, since width alone can grow within a bucket. */
    private fun decodeEdge(size: IntSize) = thumbnailDecodeMaxEdge(size.width, size.height, 1f)

    /** Exercise the configuration change on the activity without changing the user's rotation preference. */
    private fun rotate(
        request: Int,
        expected: Int,
    ) {
        rule.runOnIdle { rule.activity.requestedOrientation = request }
        rule.waitUntil(WAIT_MS) { rule.activity.resources.configuration.orientation == expected }
        rule.waitForIdle()
    }

    /** Wait for a single actionable button over the retained frame. */
    private fun awaitRetry() =
        rule.waitUntil(WAIT_MS) {
            rule.onAllNodesWithContentDescription(retry).fetchSemanticsNodes().size == 1
        }
}

/** Only codec timing is synthetic. Hold the still until the transfer has notified the row. */
private class DelayedGifDecoder : MediaDecodeTransport {
    val pictureRequested = CountDownLatch(1)
    val allowPicture = CountDownLatch(1)
    val playing = AtomicBoolean()

    /** Match the fixture GIF's first frame. */
    fun pixels(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }

    /** A pending decode makes the already completed transfer repeat its load request. */
    override fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): Bitmap {
        pictureRequested.countDown()
        check(allowPicture.await(WAIT_MS, TimeUnit.MILLISECONDS))
        return pixels()
    }

    /** GIFs need no EXIF orientation. */
    override fun inspect(bytes: ByteArray) = null

    /** Observe the production drawable starting and stopping before removing its local file. */
    override fun animation(
        bytes: ByteArray,
        edge: Int,
    ) = IsolatedAnimationDrawable(
        pixels(),
        object : AnimationSessionControl {
            private var open = true

            override fun play() = playing.set(true)

            override fun pause() = playing.set(false)

            override fun isOpen() = open

            override fun close() {
                open = false
                playing.set(false)
            }
        },
    )
}
