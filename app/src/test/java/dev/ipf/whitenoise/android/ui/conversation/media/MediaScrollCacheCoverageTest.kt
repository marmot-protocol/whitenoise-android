package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.displayThumbnailRequest
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Invariant gate for #5801 and #5974: voice and video scroll-in paths must cache durations by stable identity, pass
 * [dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain] on received cold voice probes, and defer eager
 * ephemeral decryption when local bytes and cached presentation metadata are already present. After a restart, with
 * an empty memory cache, a clip on the phone takes its poster and length from the encrypted store and is not copied
 * out, while a clip that is not on the phone shows no saved poster and still downloads in place on a tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaScrollCacheCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val root = "src/main/java/dev/ipf/whitenoise/android"
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val copies = AtomicInteger()
    private var opens = 0

    /** A fresh process: a real controller over an empty memory cache, with only the native transfer replaced. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.verifyVideo()
    }

    /** Closes the fixture. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** A chat bubble for a clip on the phone shows its saved poster's length and copies nothing. */
    @Test
    fun aSavedPosterLetsAChatBubbleSkipTheCopy() {
        retainClipOnThePhoneWithASavedPoster()
        composeRule.setContent { WhiteNoiseTheme { VideoBubble() } }
        assertLengthShownWithoutACopy()
    }

    /** An album or Shared media tile for a clip on the phone shows its saved poster's length and copies nothing. */
    @Test
    fun aSavedPosterLetsAGridTileSkipTheCopy() {
        retainClipOnThePhoneWithASavedPoster()
        composeRule.setContent { WhiteNoiseTheme { VideoTile() } }
        assertLengthShownWithoutACopy()
    }

    /**
     * A poster saved at a small size, as a Shared media tile saves it, still lets a larger chat bubble skip the copy:
     * the bubble shows it with its length, and nothing is copied until the clip is played.
     */
    @Test
    fun aSmallSavedPosterLetsALargerBubbleWaitForPlay() {
        retainClipOnThePhoneWithASavedPoster(maxEdgePx = SMALL_EDGE_PX)
        composeRule.setContent { WhiteNoiseTheme { VideoBubble() } }
        assertLengthShownWithoutACopy()
        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0)).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            opens == 1
        }
        composeRule.runOnIdle { assertEquals("the tap copied the clip instead of opening it", 0, copies.get()) }
    }

    /**
     * A poster and length shown from memory, as an upload's poster or a tile whose earlier save was cut short leaves
     * them, are saved when the tile shows them, so a reopen with an empty memory cache copies nothing.
     */
    @Test
    fun aPosterShownFromMemoryIsSavedForAReopenWithAnEmptyMemoryCache() {
        fixture.state.network.activeNetworkTypesSnapshot = emptySet<MediaAutoDownloadNetwork>()
        fixture.retainNatively(0, ByteArray(64) { it.toByte() })
        val key = controller.mediaCacheKey(MediaDownloadIntegrationFixture.ACCOUNT, request(0).messageIdHex, 0)
        composeRule.runOnIdle {
            val poster = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            val token = AttachmentBodyFence.capture(MediaDownloadIntegrationFixture.ACCOUNT)
            assertTrue(controller.cacheThumbnail(request(0).messageIdHex, 0, poster, FULL_EDGE_PX, token, LENGTH_MS))
        }
        var shown by mutableStateOf(true)
        composeRule.setContent { WhiteNoiseTheme { if (shown) VideoBubble() } }
        assertLengthShownWithoutACopy()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.thumbnails.storedSources().any { it.attachmentKey == key }
        }
        composeRule.runOnIdle {
            shown = false
            fixture.state.removeMediaMemoryCacheEntry(key)
        }
        composeRule.runOnIdle {
            assertNull(controller.thumbnailEntryFor(request(0).messageIdHex, 0))
            shown = true
        }
        assertLengthShownWithoutACopy()
    }

    /** A saved poster of a clip that is no longer on the phone is not shown, and a tap downloads it in place. */
    @Test
    fun aSavedPosterOfAClipNotOnThePhoneIsNotShownAndATapDownloads() {
        savePoster()
        composeRule.setContent { WhiteNoiseTheme { VideoTile(countCopies = false) } }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule
                .onAllNodesWithContentDescription(appString(R.string.media_tap_to_download))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.runOnIdle {
            assertTrue(composeRule.onAllNodesWithText(LENGTH_TEXT).fetchSemanticsNodes().isEmpty())
            assertNull(controller.thumbnailEntryFor(request(0).messageIdHex, 0))
        }
        composeRule.onNodeWithTag(TILE_TAG).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        composeRule.runOnIdle { assertEquals("a download tap opened the viewer", 0, opens) }
    }

    /** Puts the clip in MDK, offline, and saves its poster with [LENGTH_MS] as an earlier process would have. */
    private fun retainClipOnThePhoneWithASavedPoster(maxEdgePx: Int = MediaPipeline.THUMBNAIL_MAX_EDGE_PX) {
        fixture.state.network.activeNetworkTypesSnapshot = emptySet<MediaAutoDownloadNetwork>()
        fixture.retainNatively(0, ByteArray(64) { it.toByte() })
        savePoster(maxEdgePx)
    }

    /** Writes a [maxEdgePx] poster with [LENGTH_MS] to the encrypted store, leaving the memory cache empty. */
    private fun savePoster(maxEdgePx: Int = MediaPipeline.THUMBNAIL_MAX_EDGE_PX) {
        val poster = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        composeRule.runOnIdle {
            val thumbnailRequest = checkNotNull(controller.displayThumbnailRequest(request(0).messageIdHex, 0, clip))
            fixture.thumbnails.write(
                thumbnailRequest.source,
                MediaThumbnail(poster, maxEdgePx, LENGTH_MS),
                thumbnailRequest.generation,
            )
            assertNull(controller.thumbnailEntryFor(request(0).messageIdHex, 0))
        }
    }

    /**
     * Waits until the tile shows the saved length and offers Play, which it does only once its local probes have
     * answered and the copy decision is made, then checks that no copy started. The poster carries the same label as
     * Play and can appear while those probes still run and a tap does nothing, so both labels must be present.
     */
    private fun assertLengthShownWithoutACopy() {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(LENGTH_TEXT).fetchSemanticsNodes().isNotEmpty() &&
                composeRule
                    .onAllNodesWithContentDescription(appString(R.string.reply_media_video), useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .size == POSTER_AND_PLAY_LABELS
        }
        composeRule.runOnIdle {
            assertEquals("a clip on the phone with a saved poster was copied", 0, copies.get())
            assertEquals(LENGTH_MS, controller.thumbnailEntryFor(request(0).messageIdHex, 0)?.durationMs)
            assertEquals("a local clip was downloaded", 0, fixture.calls.size)
        }
    }

    /** Counts each copy of the clip out of protected storage. */
    private val resolver: VideoViewerFileResolver = { _, _, _, _, _, _, _ ->
        copies.incrementAndGet()
        File.createTempFile("saved-poster", ".mp4").apply { deleteOnExit() }
    }

    /** The production chat bubble for the clip. */
    @Composable
    private fun VideoBubble() {
        MediaVideoBubble(
            item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
            attachmentIndex = 0,
            reference = clip,
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = { opens++ },
            mine = false,
            videoFileResolver = resolver,
        )
    }

    /**
     * The production album and Shared media tile for the clip. With [countCopies] off it keeps the production resolver,
     * which fetches a clip that is not on the phone through MDK.
     */
    @Composable
    private fun VideoTile(countCopies: Boolean = true) {
        MediaVideoGridTile(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = clip,
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = { opens++ },
            overflowCount = 0,
            modifier = Modifier.size(160.dp).testTag(TILE_TAG),
            videoFileResolver = if (countCopies) resolver else ::resolveVideoViewerFile,
        )
    }

    private val clip = reference(0).copy(fileName = "clip.mp4", mediaType = "video/mp4")

    /** Voice duration probes key by stable identity and propagate the received trust domain. */
    @Test
    fun voiceDurationCacheAndBubbleDeferScrollInDecryption() {
        val playback = appModuleSource("$root/audio/VoicePlaybackController.kt")
        val probeStart = playback.indexOf("internal suspend fun probeDuration(")
        assertTrue("VoicePlaybackController must declare probeDuration", probeStart >= 0)
        val probeEnd = playback.indexOf("\n\n", probeStart).takeIf { it > probeStart } ?: playback.length
        val probeDecl = playback.substring(probeStart, probeEnd)
        assertTrue(
            "probeDuration must delegate cacheKey and domain to durationCache.probeOrGet",
            "durationCache.probeOrGet(file, cacheKey, domain)" in probeDecl,
        )
        val cache = appModuleSource("$root/audio/VoiceDurationCache.kt").functionBody("probeOrGet")
        assertTrue("probeOrGet must check key before probing", "get(key)" in cache)
        assertTrue(
            "probeOrGet must pass domain to IsolatedMediaDecoder.probe",
            ".probe(file, 1, false, domain)" in cache,
        )

        val voice = appModuleSource("$root/ui/conversation/media/MediaVoice.kt")
        val bubble = voice.functionBody("MediaVoiceBubble")
        assertTrue(
            "MediaVoiceBubble must seed totalDurationMs from cachedDurationMs",
            "cachedDurationMs(durationCacheKey)" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must compute receivedVoiceTrustDomain",
            "receivedVoiceTrustDomain(" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must wait for local availability when a cached duration is present",
            "shouldWaitForCachedVoiceAvailability(" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must defer eager materialization when cached and duration known",
            "deferLocalMaterialization =" in bubble && "voiceReadyDeferred" in bubble,
        )
        assertTrue(
            "MediaVoiceBubble must invalidate cached duration on corrupt cache",
            "clearCachedDuration(durationCacheKey)" in bubble,
        )
    }

    /** Video poster state caches and seeds duration and defers eager scroll-in decryption across bubble and grid. */
    @Test
    fun videoPosterStateCachesDurationAndDefersScrollInDecryption() {
        val poster = appModuleSource("$root/ui/conversation/media/ReceivedVideoPoster.kt")
        val rememberState = poster.functionBody("rememberVideoPosterState")
        assertTrue(
            "rememberVideoPosterState must seed initialDurationMs",
            "initialDurationMs = cached?.durationMs" in rememberState,
        )
        assertTrue(
            "ReceivedVideoPoster must record duration when poster is already cached",
            "recordCachedDuration(" in poster,
        )

        val lifecycle = appModuleSource("$root/ui/conversation/media/EphemeralVideoLifecycle.kt")
        val effect = lifecycle.functionBody("videoMaterializationEffect")
        assertTrue(
            "videoMaterializationEffect must honor deferLocalMaterialization",
            "deferLocalMaterialization" in effect,
        )

        val video = appModuleSource("$root/ui/conversation/media/MediaVideo.kt")
        val loadState = video.functionBody("rememberVideoTileLoadState")
        assertTrue(
            "rememberVideoTileLoadState must compute cachedDeferredReady",
            "canDeferCachedMaterialization(" in loadState,
        )
        assertTrue(
            "VideoTileLoadState.isLocalReady must include cachedDeferredReady",
            "fun isLocalReady(localFile: File?): Boolean = localFile != null || cachedDeferredReady" in video,
        )

        val grid =
            appModuleSource("$root/ui/conversation/media/MediaVideoGridTile.kt").functionBody("MediaVideoGridTile")
        assertTrue(
            "MediaVideoGridTile must check shared load.isLocalReady readiness",
            "load.isLocalReady(localFile)" in grid,
        )
        assertTrue(
            "MediaVideoGridTile must count retained bytes only in the explicit-download gallery",
            "val readyPlay = load.readyToPlay(localFile, includeRetained = !materializeAutomatically)" in grid,
        )
        assertTrue(
            "MediaVideoGridTile must drive the play disc from the computed readiness",
            Regex("""VideoGridTilePlayDisc\(\s*readyPlay = readyPlay,""").containsMatchIn(grid),
        )
    }

    private companion object {
        const val TILE_TAG = "saved-poster-tile"
        const val LENGTH_MS = 9_000L
        const val LENGTH_TEXT = "0:09"
        const val WAIT_MILLIS = 30_000L
        const val POSTER_AND_PLAY_LABELS = 2
        const val SMALL_EDGE_PX = 128
        const val FULL_EDGE_PX = MediaPipeline.THUMBNAIL_MAX_EDGE_PX
    }
}
