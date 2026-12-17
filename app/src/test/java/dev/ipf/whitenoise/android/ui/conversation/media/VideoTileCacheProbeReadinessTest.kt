package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Mounts each production tile with only its off-main local-file probe held at the real disk boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class VideoTileCacheProbeReadinessTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun gridRetainedFileNeverOffersDownloadWhileItsProbeIsHeld() = exercise(bubble = false, retained = true)

    @Test
    fun bubbleRetainedFileNeverOffersDownloadWhileItsProbeIsHeld() = exercise(bubble = true, retained = true)

    @Test
    fun gridKnownMissOffersDownloadOnlyAfterItsProbeCompletes() = exercise(bubble = false, retained = false)

    @Test
    fun bubbleKnownMissOffersDownloadOnlyAfterItsProbeCompletes() = exercise(bubble = true, retained = false)

    @Test
    fun bubbleSentDiskMissNeverOffersDownloadWhileIntentSettles() {
        exerciseRetainedWithoutDiskCopy(bubble = true, mine = true, holdMdkProbe = false)
    }

    @Test
    fun gridSentDiskMissNeverOffersDownloadWhileIntentSettles() {
        exerciseRetainedWithoutDiskCopy(bubble = false, mine = true, holdMdkProbe = false)
    }

    @Test
    fun bubbleReceivedMdkRetainedNeverOffersDownloadWhileMdkProbeOrIntentIsPending() {
        exerciseRetainedWithoutDiskCopy(bubble = true, mine = false, holdMdkProbe = true)
    }

    @Test
    fun gridReceivedMdkRetainedNeverOffersDownloadWhileMdkProbeOrIntentIsPending() {
        exerciseRetainedWithoutDiskCopy(bubble = false, mine = false, holdMdkProbe = true)
    }

    private fun exercise(
        bubble: Boolean,
        retained: Boolean,
    ) {
        val fixture = ProbeFixture(bubble, retained)
        var mounted by mutableStateOf(true)
        try {
            composeRule.setContent { if (mounted) WhiteNoiseTheme { MountedTile(fixture) } }
            composeRule.waitUntil(10_000) { fixture.entered.count == 0L }
            nodes(R.string.media_tap_to_download).assertCountEquals(0)
            nodes(R.string.media_opening).assertCountEquals(1)
            nodes(R.string.media_downloading).assertCountEquals(0)
            composeRule.onNodeWithTag(videoAttachmentOpenTestTag(fixture.messageId, 0)).performClick()
            composeRule.waitForIdle()
            fixture.assertNoTransfer()
            fixture.release.countDown()
            val expected = if (retained) R.string.reply_media_video else R.string.media_tap_to_download
            composeRule.waitUntil(10_000) { nodes(expected).fetchSemanticsNodes().isNotEmpty() }
            if (retained) nodes(R.string.media_tap_to_download).assertCountEquals(0)
            fixture.assertNoTransfer()
        } finally {
            fixture.release.countDown()
            composeRule.runOnIdle { mounted = false }
            composeRule.waitForIdle()
            fixture.close()
        }
    }

    /**
     * Steps frame-by-frame across host disk miss, MDK retention probe, and intent settlement to verify
     * Download is never offered on any intermediate frame before materialization shows Play.
     */
    private fun exerciseRetainedWithoutDiskCopy(
        bubble: Boolean,
        mine: Boolean,
        holdMdkProbe: Boolean,
    ) {
        val fixture =
            ProbeFixture(
                bubble = bubble,
                retained = false,
                mine = mine,
                mdkRetained = true,
                holdMdkProbe = holdMdkProbe,
            )
        var mounted by mutableStateOf(true)
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setContent { if (mounted) WhiteNoiseTheme { MountedTile(fixture) } }
            awaitSignalWhileSteppingFrames(fixture.entered, "Disk probe did not start")
            fixture.release.countDown()
            assertTrue("Disk probe did not finish", fixture.diskProbeReturned.await(10, TimeUnit.SECONDS))
            if (holdMdkProbe) {
                awaitSignalWhileSteppingFrames(fixture.mdkEntered, "MDK probe did not start")
                repeat(5) {
                    composeRule.mainClock.advanceTimeByFrame()
                    nodes(R.string.media_tap_to_download).assertCountEquals(0)
                    nodes(R.string.media_opening).assertCountEquals(1)
                }
                fixture.mdkRelease.countDown()
            }
            var ready = false
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                composeRule.mainClock.advanceTimeByFrame()
                nodes(R.string.media_tap_to_download).assertCountEquals(0)
                if (nodes(R.string.reply_media_video).fetchSemanticsNodes().isNotEmpty()) {
                    ready = true
                    break
                }
                Thread.sleep(10)
            }
            assertTrue("Retained video tile never reached Play affordance", ready)
            fixture.assertNoTransfer()
        } finally {
            fixture.release.countDown()
            fixture.mdkRelease.countDown()
            composeRule.mainClock.autoAdvance = true
            composeRule.runOnIdle { mounted = false }
            composeRule.waitForIdle()
            fixture.close()
        }
    }

    /** Pumps Compose frames while waiting for an off-main signal so IO->Main hops never stall with autoAdvance off. */
    private fun awaitSignalWhileSteppingFrames(
        signal: CountDownLatch,
        message: String,
    ) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (signal.count > 0L && System.currentTimeMillis() < deadline) {
            composeRule.mainClock.advanceTimeByFrame()
            nodes(R.string.media_tap_to_download).assertCountEquals(0)
            Thread.sleep(10)
        }
        assertTrue(message, signal.count == 0L)
    }

    private fun nodes(resource: Int) =
        composeRule.onAllNodesWithContentDescription(
            ApplicationProvider.getApplicationContext<Context>().getString(resource),
        )

    @Composable
    private fun MountedTile(fixture: ProbeFixture) {
        if (fixture.bubble) {
            MediaVideoBubble(
                item = localTimelineMessage(timelineAppMessage(fixture.messageId)),
                attachmentIndex = 0,
                reference = fixture.reference,
                controller = fixture.controller,
                appState = fixture.host.state,
                onOpenConversationMedia = {},
                mine = fixture.mine,
                videoFileResolver = fixture.videoFileResolver,
                cacheFileProbe = fixture.probe,
            )
        } else {
            MediaVideoGridTile(
                messageIdHex = fixture.messageId,
                attachmentIndex = 0,
                reference = fixture.reference,
                controller = fixture.controller,
                appState = fixture.host.state,
                mine = fixture.mine,
                onTap = {},
                overflowCount = 0,
                modifier = Modifier.size(160.dp),
                videoFileResolver = fixture.videoFileResolver,
                cacheFileProbe = fixture.probe,
            )
        }
    }
}

/** Owns synthetic cache bytes and a suspended disk boundary, never a network or another test's cache entry. */
private class ProbeFixture(
    val bubble: Boolean,
    retained: Boolean,
    val mine: Boolean = false,
    mdkRetained: Boolean = false,
    holdMdkProbe: Boolean = false,
) : AutoCloseable {
    val host = MediaDownloadIntegrationFixture()
    val controller =
        ConversationController(
            appState = host.state,
            initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
        )
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val index = if (bubble) 22 else 23
    val messageId = request(index).messageIdHex
    val reference = reference(index).copy(fileName = "video.mp4", mediaType = "video/mp4")
    private val slot =
        EphemeralPlaybackSlot(
            context.cacheDir,
            MediaCacheDirs.VIDEO,
            messageId,
            0,
            reference.sourceEpoch,
            reference.ciphertextSha256,
        )
    private var cacheFile: File = EphemeralPlaybackStore.allocateFile(context.cacheDir, MediaCacheDirs.VIDEO)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val diskProbeReturned = CountDownLatch(1)
    val mdkEntered = CountDownLatch(1)
    val mdkRelease = CountDownLatch(1)
    val probe: VideoAttachmentCacheProbe = { probeContext, id, attachment, descriptor ->
        assertNotEquals("Disk probing must stay off Main", Looper.getMainLooper(), Looper.myLooper())
        entered.countDown()
        check(release.await(20, TimeUnit.SECONDS)) { "Synthetic video cache probe was not released" }
        cachedVideoAttachmentFile(probeContext, id, attachment, descriptor).also {
            diskProbeReturned.countDown()
        }
    }
    val videoFileResolver: VideoViewerFileResolver = { _, _, _, _, _, _, _ ->
        val entry = EphemeralPlaybackStore.beginPublication(slot)
        entry.file.parentFile!!.mkdirs()
        entry.file.writeBytes(byteArrayOf(1, 2, 3, 4))
        EphemeralPlaybackStore.commitPublication(entry)
        cacheFile = entry.file
        cacheFile
    }

    init {
        EphemeralPlaybackStore.detachForInvalidation(slot)?.delete()
        if (retained) {
            val entry = EphemeralPlaybackStore.beginPublication(slot)
            entry.file.parentFile!!.mkdirs()
            entry.file.writeBytes(byteArrayOf(1, 2, 3, 4))
            EphemeralPlaybackStore.commitPublication(entry)
            cacheFile = entry.file
        }
        if (mdkRetained) host.retainNatively(index, byteArrayOf(1, 2, 3, 4))
        if (holdMdkProbe) {
            host.onLocalAssetProbe = {
                mdkEntered.countDown()
                check(mdkRelease.await(20, TimeUnit.SECONDS)) { "Synthetic MDK probe was not released" }
            }
        }
    }

    fun assertNoTransfer() {
        assertTrue("A cache probe alone must not request remote bytes", host.calls.isEmpty())
        assertEquals(0, host.explicitDemands.get())
        assertEquals(0, host.automaticDemands.get())
    }

    override fun close() {
        release.countDown()
        mdkRelease.countDown()
        host.close()
        cacheFile.delete()
    }
}
