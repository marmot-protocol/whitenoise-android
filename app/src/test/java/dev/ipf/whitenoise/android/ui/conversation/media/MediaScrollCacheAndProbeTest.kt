package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.mergeThumbnailUpdate
import dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaProbe
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.cacheThumbnail
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies #5801: cached voice notes and videos reuse durations and posters across ephemeral filename rotation,
 * skip eager scroll-in decryption and redundant isolated probes, and still play or open in one tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaScrollCacheAndProbeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    /** Clears duration caches and sets up a fresh group controller before each test. */
    @Before
    fun setUp() {
        VoicePlaybackController.clearDurationCache()
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
    }

    /** Restores default test media transport and clears caches after each test. */
    @After
    fun tearDown() {
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        VoicePlaybackController.clearDurationCache()
        fixture.close()
    }

    /** Probing two different randomized ephemeral filenames under one stable key hits the isolated probe only once. */
    @Test
    fun voiceDurationCacheSurvivesEphemeralFilenameRotation() =
        runTest {
            val probes = AtomicInteger(0)
            IsolatedMediaDecoder.installTestTransport(CountingProbeTransport(probes, durationMs = 12_400L))
            val first = File.createTempFile("ephemeral-a-", ".bin").apply { deleteOnExit() }
            val second = File.createTempFile("ephemeral-b-", ".bin").apply { deleteOnExit() }
            val key = "acct:msg#0#1:${"ab".repeat(32)}"

            assertNull(VoicePlaybackController.cachedDuration(key))
            assertEquals(12_400, VoicePlaybackController.probeDuration(first, cacheKey = key))
            assertEquals(12_400, VoicePlaybackController.cachedDuration(key))
            assertEquals(12_400, VoicePlaybackController.probeDuration(second, cacheKey = key))
            assertEquals("second randomized filename must reuse cached duration", 1, probes.get())

            VoicePlaybackController.removeCachedDuration(key)
            assertNull(VoicePlaybackController.cachedDuration(key))
        }

    /** Received voice trust domain binds to conversation + sender and fails closed for own or unpinned clips. */
    @Test
    fun receivedVoiceTrustDomainRequiresPinnedReceivedSender() {
        val pinnedRef = reference(0).copy(sourceEpoch = 3uL, ciphertextSha256 = "ab".repeat(32))
        val sender = "cd".repeat(32)
        val expected = AutomaticAvDomain.received(controller.mediaTrustDomain, sender)
        assertTrue(controller.mediaTrustDomain is MediaTrustDomain.Conversation)
        assertEquals(expected, receivedVoiceTrustDomain(controller, pinnedRef, mine = false, sender = sender))
        assertNull(receivedVoiceTrustDomain(controller, pinnedRef, mine = true, sender = sender))
        assertNull(receivedVoiceTrustDomain(controller, pinnedRef, mine = false, sender = null))
        assertNull(
            receivedVoiceTrustDomain(controller, pinnedRef.copy(sourceEpoch = 0uL), mine = false, sender = sender),
        )
    }

    /** A cached voice bubble with a known duration skips eager scroll-in decryption and plays on tap. */
    @Test
    fun cachedVoiceScrollInSkipsEagerDecryptionAndPlaysOnTap() {
        fixture.retainNatively(0, AUDIO_BYTES)
        val ref = reference(0).copy(fileName = "clip.m4a", mediaType = "audio/mp4")
        val pillKey = voicePlaybackKey(request(0).messageIdHex, 0, ref.sourceEpoch)
        val cacheKey = voiceDurationCacheKey(controller, pillKey, ref)
        val runtime = SpyVoiceRuntime(initialDurations = mapOf(cacheKey to 12_000))

        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalVoiceAttachmentPresentationRuntime provides runtime) {
                    MediaVoiceBubble(
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = ref,
                        controller = controller,
                        appState = fixture.state,
                        presentationOwner = Any(),
                        mine = false,
                    )
                }
            }
        }
        awaitVoicePlayAffordance()

        composeRule.onNodeWithText("0:12").assertIsDisplayed()
        assertEquals("scroll-in with cached duration must not decrypt eagerly", 0, runtime.materializations.get())
        assertEquals("scroll-in with cached duration must not re-probe", 0, runtime.durationProbes.get())

        composeRule.onNodeWithTag(VOICE_CARD_TAG).assertIsDisplayed()
        val playLabel = ApplicationProvider.getApplicationContext<Context>().getString(R.string.voice_message_play)
        composeRule.onNodeWithContentDescription(playLabel).assertIsDisplayed().performClick()
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            runtime.plays.get() == 1
        }
        assertEquals("tapping Play must rematerialize locally once", 1, runtime.materializations.get())
        assertTrue("tapping Play on a cached clip must not request remote download", fixture.calls.isEmpty())
    }

    /**
     * With audio auto-download enabled, a cached voice note waits for the off-main local availability check before
     * starting automatic work, so holding that probe still produces zero eager decryptions and plays on tap.
     */
    @Test
    fun cachedVoiceScrollInWithAutoDownloadWaitsForLocalProbeBeforeMaterializing() {
        enableWifiAudioAutoDownload()
        fixture.retainNatively(0, AUDIO_BYTES)
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        fixture.onLocalAssetProbe = {
            probeEntered.countDown()
            releaseProbe.await(WAIT_MS, TimeUnit.MILLISECONDS)
        }
        val ref = reference(0).copy(fileName = "clip.m4a", mediaType = "audio/mp4")
        val pillKey = voicePlaybackKey(request(0).messageIdHex, 0, ref.sourceEpoch)
        val cacheKey = voiceDurationCacheKey(controller, pillKey, ref)
        val runtime = SpyVoiceRuntime(initialDurations = mapOf(cacheKey to 12_000))

        try {
            setVoiceBubbleContent(ref, runtime)
            composeRule.waitUntil(WAIT_MS) { probeEntered.count == 0L }
            settle()
            assertEquals(0, runtime.materializations.get())
            assertTrue(fixture.calls.isEmpty())
        } finally {
            releaseProbe.countDown()
        }
        awaitVoicePlayAffordance()

        composeRule.onNodeWithText("0:12").assertIsDisplayed()
        assertEquals(0, runtime.materializations.get())
        val playLabel = ApplicationProvider.getApplicationContext<Context>().getString(R.string.voice_message_play)
        composeRule.onNodeWithContentDescription(playLabel).assertIsDisplayed().performClick()
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            runtime.plays.get() == 1
        }
        assertEquals(1, runtime.materializations.get())
        assertTrue(fixture.calls.isEmpty())
    }

    /** Tapping Play on a deferred cached voice bubble lazily rematerializes and starts playback in one tap. */
    @Test
    fun playOrRevalidateVoiceFileRematerializesWhenDeferredFileIsNull() =
        runTest {
            fixture.retainNatively(0, AUDIO_BYTES)
            val ref = reference(0).copy(fileName = "clip.m4a", mediaType = "audio/mp4")
            val runtime = SpyVoiceRuntime()
            val played = mutableListOf<File>()
            var missing = false
            val req =
                VoiceAttachmentMaterializationRequest(
                    context = ApplicationProvider.getApplicationContext(),
                    controller = controller,
                    presentationOwner = Any(),
                    messageIdHex = request(0).messageIdHex,
                    attachmentIndex = 0,
                    reference = ref,
                    mine = false,
                    priority = AttachmentDownloadPriority.Interactive,
                )

            playOrRevalidateVoiceFile(
                file = null,
                request = req,
                runtime = runtime,
                retainedPlaintextOnEntry = false,
                validate = { it },
                onMissing = { missing = true },
                onPlay = { played += it },
            )

            assertFalse(missing)
            assertEquals(1, runtime.materializations.get())
            assertEquals(1, played.size)
        }

    /** Merging thumbnail updates preserves positive video durations without downgrading larger bitmaps. */
    @Test
    fun mergeThumbnailUpdatePreservesDurationAndLargerBitmap() {
        val small = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val large = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)

        val initial = null.mergeThumbnailUpdate(large, maxEdgePx = 512, durationMs = 0L)
        assertNotNull(initial)
        assertEquals(0L, initial!!.durationMs)

        val learnedDuration = initial.mergeThumbnailUpdate(small, maxEdgePx = 128, durationMs = 15_000L)
        assertNotNull(learnedDuration)
        assertSame("larger bitmap must not be downgraded when recording duration", large, learnedDuration!!.bitmap)
        assertEquals(512, learnedDuration.maxEdgePx)
        assertEquals(15_000L, learnedDuration.durationMs)

        assertNull(learnedDuration.mergeThumbnailUpdate(small, maxEdgePx = 128, durationMs = 15_000L))

        val upgraded = learnedDuration.mergeThumbnailUpdate(large, maxEdgePx = 768, durationMs = 0L)
        assertNotNull(upgraded)
        assertEquals(768, upgraded!!.maxEdgePx)
        assertEquals("larger decode without duration must keep cached duration", 15_000L, upgraded.durationMs)
    }

    /** Cached video bubble and grid tile skip scroll-in decryption and still open in one tap. */
    @Test
    fun cachedVideoBubbleAndGridTileSkipScrollDecryptionAndOpenOnTap() {
        fixture.retainNatively(0, VIDEO_BYTES)
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        controller.cacheThumbnail(request(0).messageIdHex, 0, bitmap, maxEdgePx = 512, durationMs = 15_000L)
        val probes = AtomicInteger(0)
        IsolatedMediaDecoder.installTestTransport(CountingProbeTransport(probes, durationMs = 15_000L))
        val materializations = AtomicInteger(0)
        val opened = AtomicInteger(0)
        val ref = reference(0).copy(fileName = "clip.mp4", mediaType = "video/mp4")

        composeRule.setContent {
            WhiteNoiseTheme {
                MediaVideoBubble(
                    item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
                    attachmentIndex = 0,
                    reference = ref,
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = { opened.incrementAndGet() },
                    mine = false,
                    modifier = Modifier.size(160.dp),
                    videoFileResolver = { _, _, _, _, _, _, _ ->
                        materializations.incrementAndGet()
                        File.createTempFile("unexpected-video-", ".bin").apply { deleteOnExit() }
                    },
                )
            }
        }
        awaitVideoPlayAffordance(expectedLabels = 1)
        composeRule.onNodeWithText("0:15").assertIsDisplayed()
        assertEquals("cached poster + duration must skip eager video decryption", 0, materializations.get())
        assertEquals("cached poster + duration must skip isolated probe", 0, probes.get())

        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0)).performClick()
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            opened.get() == 1
        }
        assertEquals(0, materializations.get())
    }

    /** A grid tile with cached poster + duration also skips eager decryption and opens in one tap. */
    @Test
    fun cachedVideoGridTileSkipsScrollDecryptionAndOpensOnTap() {
        fixture.retainNatively(0, VIDEO_BYTES)
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        controller.cacheThumbnail(request(0).messageIdHex, 0, bitmap, maxEdgePx = 512, durationMs = 9_000L)
        val materializations = AtomicInteger(0)
        val opened = AtomicInteger(0)
        val ref = reference(0).copy(fileName = "clip.mp4", mediaType = "video/mp4")

        composeRule.setContent {
            WhiteNoiseTheme {
                MediaVideoGridTile(
                    messageIdHex = request(0).messageIdHex,
                    attachmentIndex = 0,
                    reference = ref,
                    controller = controller,
                    appState = fixture.state,
                    mine = false,
                    onTap = { opened.incrementAndGet() },
                    overflowCount = 0,
                    modifier = Modifier.size(160.dp),
                    videoFileResolver = { _, _, _, _, _, _, _ ->
                        materializations.incrementAndGet()
                        File.createTempFile("unexpected-grid-", ".bin").apply { deleteOnExit() }
                    },
                )
            }
        }
        awaitVideoPlayAffordance(expectedLabels = 2)
        composeRule.onNodeWithText("0:09").assertIsDisplayed()
        assertEquals(0, materializations.get())

        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0)).performClick()
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            opened.get() == 1
        }
        assertEquals(0, materializations.get())
    }

    /** Enables validated Wi-Fi connectivity and audio auto-download in the test fixture. */
    private fun enableWifiAudioAutoDownload() {
        val network = fixture.state.network
        network.hasActiveNetworkSnapshot = true
        network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
        network.validatedInternetNetworks.update(1L, available = true)
        network.noteUsableValidatedInternetSnapshot()
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Audio, MediaAutoDownloadNetwork.WiFi, true)
        assertTrue(fixture.state.shouldAutoDownloadMedia(MediaAutoDownloadType.Audio))
    }

    /** Mounts a received [MediaVoiceBubble] backed by [runtime] for scroll-in tests. */
    private fun setVoiceBubbleContent(
        ref: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
        runtime: SpyVoiceRuntime,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalVoiceAttachmentPresentationRuntime provides runtime) {
                    MediaVoiceBubble(
                        messageIdHex = request(0).messageIdHex,
                        attachmentIndex = 0,
                        reference = ref,
                        controller = controller,
                        appState = fixture.state,
                        presentationOwner = Any(),
                        mine = false,
                    )
                }
            }
        }
    }

    /** Waits for Play inside the tagged control, accounting for the grid poster's matching label. */
    private fun awaitVideoPlayAffordance(expectedLabels: Int) {
        val playLabel = ApplicationProvider.getApplicationContext<Context>().getString(R.string.reply_media_video)
        val control = hasTestTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0))
        val labels =
            composeRule.onAllNodes(
                hasAnyAncestor(control) and hasContentDescription(playLabel),
                useUnmergedTree = true,
            )
        composeRule.waitUntil(WAIT_MS) {
            labels.fetchSemanticsNodes().size == expectedLabels
        }
    }

    /** Waits until the voice bubble offers Play, which it does only once its off-main local probe has answered. */
    private fun awaitVoicePlayAffordance() {
        val playLabel = ApplicationProvider.getApplicationContext<Context>().getString(R.string.voice_message_play)
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(playLabel).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Advances Compose idle passes so off-main cache probes settle before assertions. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            Thread.sleep(SETTLE_STEP_MS)
        }
        composeRule.waitForIdle()
    }

    private class CountingProbeTransport(
        private val probes: AtomicInteger,
        private val durationMs: Long,
    ) : MediaDecodeTransport {
        /** Unused image-decode hook for duration probe tests. */
        override fun decode(
            bytes: ByteArray,
            edge: Int,
            oriented: Boolean,
            operation: Int,
        ): Bitmap? = null

        /** Unused image-inspection hook for duration probe tests. */
        override fun inspect(bytes: ByteArray): ImageInspection? = null

        /** Counts probe invocations and returns the configured fixed duration. */
        override fun probe(
            file: File,
            edge: Int,
            poster: Boolean,
        ): MediaProbe {
            probes.incrementAndGet()
            return MediaProbe(durationMs = durationMs, width = 64, height = 64, poster = null)
        }
    }

    private class SpyVoiceRuntime(
        initialDurations: Map<String, Int> = emptyMap(),
    ) : VoiceAttachmentPresentationRuntime {
        private val durations = initialDurations.toMutableMap()
        val materializations = AtomicInteger(0)
        val durationProbes = AtomicInteger(0)
        val plays = AtomicInteger(0)

        override val playbackState = MutableStateFlow(VoicePlaybackController.PlaybackState())
        override val playbackFailures = MutableSharedFlow<VoicePlaybackController.PlaybackFailure>()

        /** Returns the seeded cached duration for [cacheKey], if present. */
        override fun cachedDurationMs(cacheKey: String): Int? = durations[cacheKey]

        /** Clears any seeded duration for [cacheKey]. */
        override fun clearCachedDuration(cacheKey: String) {
            durations.remove(cacheKey)
        }

        /** Counts materialization calls and allocates a throwaway local file. */
        override suspend fun materialize(request: VoiceAttachmentMaterializationRequest): File {
            materializations.incrementAndGet()
            return File.createTempFile("spy-voice-", ".bin").apply { deleteOnExit() }
        }

        /** Counts duration probe calls and returns a fixed duration. */
        override suspend fun durationMs(file: File): Int {
            durationProbes.incrementAndGet()
            return 12_000
        }

        /** Records playback start without invoking platform audio. */
        override suspend fun play(
            key: String,
            file: File,
            ownerKey: String,
            source: VoicePlaybackSource,
        ): VoicePlaybackController.PlaybackStartResult {
            plays.incrementAndGet()
            return VoicePlaybackController.PlaybackStartResult.Started
        }

        /** No-op pause hook for scroll-cache tests. */
        override fun pause() = Unit

        /** No-op seek hook for scroll-cache tests. */
        override fun seekTo(
            key: String,
            positionMs: Int,
        ) = Unit

        /** No-op speed-cycle hook for scroll-cache tests. */
        override fun cycleSpeed() = Unit
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val SETTLE_ROUNDS = 4
        const val SETTLE_STEP_MS = 25L
        val AUDIO_BYTES = byteArrayOf(0x00, 0x00, 0x00, 0x14, 0x66, 0x74, 0x79, 0x70)
        val VIDEO_BYTES = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
    }
}
