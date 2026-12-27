package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.holdAutomaticImages
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * On mobile data with default settings, images load only after a tap. When a GIF still has its picture in memory but
 * its file is gone, it shows Retry over the picture. Only a tap fetches the file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeldGifRetryTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val animations = InlineAnimationTestTransport()
    private val giphyFetches = CopyOnWriteArrayList<CompletableDeferred<ByteArray?>>()
    private val lookupsAllowed = CountDownLatch(1)
    private var shown by mutableStateOf(true)
    private var motionEnabled by mutableStateOf(true)
    private var focused by mutableStateOf(true)
    private var heldShown by mutableStateOf(false)
    private var playingShown by mutableStateOf(true)
    private var restoreGiphyFetch = {}

    /** Runs on the decoding thread before a picture is ready. */
    @Volatile private var onDecode = {}

    /** Holds automatic images in an open chat, with a decoder and a GIPHY download that need no network. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.enableAutomaticImages()
        fixture.holdAutomaticImages()
        showInlineTestConversation(fixture.state, MediaDownloadIntegrationFixture.GROUP)
        openInlineTestChat(fixture.state)
        restoreGiphyFetch = replaceGiphyFetch(giphyFetches)
        IsolatedMediaDecoder.installTestTransport(RedPictures(animations) { onDecode() })
    }

    /** Drops every shared picture, the test decoder and the test download. */
    @After
    fun tearDown() {
        lookupsAllowed.countDown()
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        clearRemoteGiphyPickerCaches()
        giphyByteCache.trimToSize(0L)
        restoreGiphyFetch()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        fixture.state.accounts.forEach { fixture.state.remoteGiphyAutoLoadPreferences.removeAccount(it.accountIdHex) }
        fixture.close()
    }

    /** A GIF sent as an attachment. */
    @Test
    fun aHeldAttachmentLoadsOnlyAfterATap() {
        rememberAttachment(moves = true)
        mount { Attachment() }
        verifyOneTapFetchesOnce(FILE, { fixture.calls.size }) { fixture.calls.single().succeed(twoFrameGif()) }
    }

    /** A GIF in an album. */
    @Test
    fun aHeldAlbumTileLoadsOnlyAfterATap() {
        rememberAttachment(moves = true)
        mount { AlbumTile() }
        verifyOneTapFetchesOnce(FILE, { fixture.calls.size }) { fixture.calls.single().succeed(twoFrameGif()) }
    }

    /** A GIF from GIF search. */
    @Test
    fun aHeldGiphyMessageLoadsOnlyAfterATap() {
        rememberGiphy(moves = true)
        mount { GiphyMessage() }
        verifyOneTapFetchesOnce(string(R.string.giphy_media_preview), { giphyFetches.size }) {
            giphyFetches.single().complete(twoFrameGif())
        }
    }

    /** Only one GIF plays at a time, so the tapped one has not looked for its file yet. */
    @Test
    fun aTapLoadsAGiphyMessageWhileAnotherGifPlays() {
        tapGiphyWhileAnotherGifPlays()
        composeRule.runOnIdle { playingShown = false }
        awaitPlaying(started = 2)
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { assertEquals("One tap fetches once", 1, giphyFetches.size) }
    }

    /** A loaded file can leave memory while its GIF still waits for its turn to play. */
    @Test
    fun aGiphyFileLostBeforeItsTurnNeedsAnotherTap() {
        tapGiphyWhileAnotherGifPlays()
        giphyByteCache.trimToSize(0L)
        // Eviction while the other GIF still holds the inline slot must immediately surface Retry on the waiting card.
        awaitRetry()
        composeRule.runOnIdle { playingShown = false }
        verifyLostFileNeedsATap(fetched = 1, played = 1)
    }

    /** A returning GIF still whose automatic download is refused by MDK policy (size limit) offers Retry. */
    @Test
    fun aReturningGifRefusedByNativeSizeLimitOffersRetry() {
        fixture.enableAutomaticImages()
        fixture.automaticPolicyBlocks.set(1)
        fixture.automaticPolicyBlockReason = dev.ipf.marmotkit.PolicyBlockReasonFfi.SIZE_LIMIT
        rememberAttachment(moves = true)
        mount { Attachment() }
        awaitRetry()
        composeRule.runOnIdle { assertEquals(0, fixture.calls.size) }
    }

    /** A changed network permission makes the row ask again. MDK refuses the large file again, and Retry appears. */
    @Test
    fun aSizeRefusalStillOffersRetryAfterAPermissionRefresh() {
        fixture.enableAutomaticImages()
        fixture.automaticPolicyBlocks.set(1)
        fixture.automaticPolicyBlockReason = dev.ipf.marmotkit.PolicyBlockReasonFfi.SIZE_LIMIT
        fixture.onAutomaticPolicyBlock = {
            fixture.onAutomaticPolicyBlock = {}
            fixture.state.refreshNativeAttachmentPermissions()
        }
        rememberAttachment(moves = true)
        mount { Attachment() }
        awaitCondition { fixture.automaticDemands.get() >= 2 }
        awaitRetry()
        composeRule.runOnIdle { assertEquals(0, fixture.calls.size) }
    }

    /** With automatic network held, a persistent metadata lookup failure surfaces Retry instead of going idle. */
    @Test
    fun aPersistentMetadataFailureWhileHeldOffersRetry() {
        fixture.onLocalAssetProbe = { error("native metadata unavailable") }
        rememberAttachment(moves = true)
        mount { Attachment() }
        awaitRetry()
        composeRule.runOnIdle { assertEquals(0, fixture.calls.size) }
    }

    /** The row loads a lost file once more. When that one is lost as well, only a tap loads it. */
    @Test
    fun aGiphyFileLostAgainNeedsAnotherTap() {
        rememberGiphy(moves = true)
        mount { GiphyMessage() }
        awaitRetry()
        retryButtons().onFirst().performClick()
        awaitCondition { giphyFetches.size == 1 }
        composeRule.runOnIdle { giphyFetches.single().complete(twoFrameGif()) }
        awaitPlaying(started = 1)

        loseGiphyFile()
        verifyLostFileNeedsATap(fetched = 1, played = 1)
        loseGiphyFile()
        verifyLostFileNeedsATap(fetched = 2, played = 2)
    }

    /** Also where GIFs load by themselves, a file that keeps disappearing is not fetched in a loop. */
    @Test
    fun aGiphyFileLostAgainNeedsATapOnWifi() {
        fixture.enableAutomaticImages()
        val accountId =
            fixture.state.accounts
                .single()
                .accountIdHex
        runBlocking { assertTrue(fixture.state.remoteGiphyAutoLoadPreferences.setEnabled(accountId, true)) }
        rememberGiphy(moves = true)
        mount { GiphyMessage() }
        awaitCondition { giphyFetches.size == 1 }
        composeRule.runOnIdle { giphyFetches.single().complete(twoFrameGif()) }
        awaitPlaying(started = 1)

        loseGiphyFile()
        verifyLostFileNeedsATap(fetched = 1, played = 1)
    }

    /** On Wi-Fi, evicting a retried GIPHY file while another GIF holds the inline slot immediately shows Retry. */
    @Test
    fun aTwiceEvictedGiphyOnWifiOffersRetryWhileAnotherGifPlays() {
        fixture.enableAutomaticImages()
        val accountId =
            fixture.state.accounts
                .single()
                .accountIdHex
        runBlocking { assertTrue(fixture.state.remoteGiphyAutoLoadPreferences.setEnabled(accountId, true)) }
        giphyStills.put(PLAYING.url, still(moves = true), giphyStills.generation)
        giphyByteCache.put(PLAYING.url, twoFrameGif())
        mount {
            Column {
                if (playingShown) GiphyMessage(PLAYING)
                if (heldShown) GiphyMessage()
            }
        }
        awaitPlaying(started = 1)
        composeRule.runOnIdle { heldShown = true }
        awaitCondition { giphyFetches.size == 1 }
        composeRule.runOnIdle { giphyFetches.single().complete(twoFrameGif()) }
        awaitCondition { giphyByteCache.get(GIPHY.url) != null }
        // First eviction while queued auto-reloads once; second eviction must surface Retry immediately while queued.
        giphyByteCache.trimToSize(0L)
        awaitCondition { giphyFetches.size == 2 }
        composeRule.runOnIdle { giphyFetches.last().complete(twoFrameGif()) }
        awaitCondition { giphyByteCache.get(GIPHY.url) != null }
        giphyByteCache.trimToSize(0L)
        awaitRetry()
        composeRule.runOnIdle { assertEquals("Second eviction must wait for a tap", 2, giphyFetches.size) }
    }

    /** Enlarging a twice-evicted attachment tile must not reuse the earlier Retry consent without a fresh tap. */
    @Test
    fun resizingATwiceEvictedAttachmentGifDoesNotBypassRetryConsent() {
        var tileSize by mutableStateOf(SMALL_TILE)
        rememberAttachment(moves = true)
        mount { AlbumTile(tileSize) }
        awaitRetry()
        retryButtons().onFirst().performClick()
        awaitCondition { fixture.calls.size == 1 }
        composeRule.runOnIdle { fixture.calls.single().succeed(twoFrameGif()) }
        awaitPlaying(started = 1)

        // Evict file from both host and native storage and let playback discover it missing (sets lostAgain = true).
        composeRule.runOnIdle { focused = false }
        idleFrames()
        runBlocking { controller.evictCachedAttachment(MESSAGE, 0) }
        fixture.evictNativeAsset(0)
        composeRule.runOnIdle { focused = true }
        awaitRetry()

        // Enlarge the tile to raise requestedMaxEdgePx; must NOT auto-fetch without a new Retry tap.
        composeRule.runOnIdle { tileSize = 320.dp }
        letRequestsArrive()
        composeRule.runOnIdle { assertEquals("Resize must not reuse earlier Retry", 1, fixture.calls.size) }
        retryButtons().assertCountEquals(1)
    }

    /** An album tile whose file arrives before its picture is ready, as on any device that needs time to decode. */
    @Test
    fun anAlbumTapAllowsOneDownloadWhenTheFileArrivesBeforeThePicture() {
        verifyOneTapAllowsOneDownload { size -> AlbumTile(size) }
    }

    /** A single attachment whose file arrives before its picture is ready. The bubble grows with the display scale. */
    @Test
    fun anAttachmentTapAllowsOneDownloadWhenTheFileArrivesBeforeThePicture() {
        verifyOneTapAllowsOneDownload { size ->
            CompositionLocalProvider(LocalDensity provides Density(size / SMALL_TILE)) { Attachment() }
        }
    }

    /** A tap on another attachment asks every loading tile again, and that is no second tap on this one. */
    @Test
    fun aTapOnAnotherAttachmentIsNoSecondTapOnThisOne() {
        val tapAnother = {
            composeRule.runOnIdle { assertTrue(fixture.state.attachmentOpens.requestDownload(request(1))) }
            idleFrames()
        }
        verifyOneTapAllowsOneDownload(whileDownloading = tapAnother) { size -> AlbumTile(size) }
    }

    /**
     * Taps Retry once and holds the picture back until the finished transfer has reported its file to the tile. Then
     * the GIF plays, its file is lost and [surface] grows, which must wait for a new tap.
     */
    private fun verifyOneTapAllowsOneDownload(
        whileDownloading: () -> Unit = {},
        surface: @Composable (Dp) -> Unit,
    ) {
        val pictureAllowed = CountDownLatch(1)
        onDecode = { check(pictureAllowed.await(WAIT_MS, TimeUnit.MILLISECONDS)) }
        var size by mutableStateOf(SMALL_TILE)
        rememberAttachment(moves = true)
        mount { surface(size) }
        awaitRetry()
        val savedRequests = fixture.state.attachmentOpens.revision
        retryButtons().onFirst().performClick()
        // The tile's load must have used the tap up, and its own look for the file must have ended in a second request.
        awaitCondition { fixture.calls.size == 1 && fixture.state.attachmentOpens.revision > savedRequests }
        awaitCondition { fixture.explicitDemands.get() >= 2 }
        idleFrames()
        whileDownloading()
        composeRule.runOnIdle { fixture.calls.single().succeed(twoFrameGif()) }
        // Without a picture, only the finished transfer can tell the tile that its file is here.
        awaitCondition { !controller.hasAttachmentDownloadIntent(MESSAGE, 0) }
        pictureAllowed.countDown()
        awaitPlaying(started = 1)

        loseAttachmentFile()
        awaitRetry()
        composeRule.runOnIdle { size = SMALL_TILE * 2 }
        letRequestsArrive()
        composeRule.runOnIdle { assertEquals("Only a new tap may download the file again", 1, fixture.calls.size) }
        retryButtons().assertCountEquals(1)
    }

    /** Gives a download that nobody asked for time to reach the native side, which happens off the main thread. */
    private fun letRequestsArrive() =
        repeat(SETTLE_ROUNDS) {
            idleFrames()
            Thread.sleep(SETTLE_STEP_MS)
        }

    /** Resizing a failed attachment GIF tile must not restart loading without a tap on Retry. */
    @Test
    fun resizingAFailedAttachmentGifDoesNotRestartLoadWithoutATap() {
        fixture.enableAutomaticImages()
        var tileSize by mutableStateOf(SMALL_TILE)
        rememberAttachment(moves = true)
        mount { AlbumTile(tileSize) }
        awaitCondition { fixture.calls.size == 1 }
        composeRule.runOnIdle { fixture.calls.single().fail(java.io.IOException("offline")) }
        awaitRetry()

        composeRule.runOnIdle { tileSize = 320.dp }
        letRequestsArrive()
        composeRule.runOnIdle { assertEquals("Resize must not retry a failed GIF", 1, fixture.calls.size) }
        retryButtons().assertCountEquals(1)
    }

    /** A previously playing GIPHY card evicted while unfocused offers Retry when queued behind another GIF. */
    @Test
    fun aPreviouslyPlayingGiphyEvictedWhileUnfocusedOffersRetryWhenQueued() {
        fixture.enableAutomaticImages()
        val accountId =
            fixture.state.accounts
                .single()
                .accountIdHex
        runBlocking { assertTrue(fixture.state.remoteGiphyAutoLoadPreferences.setEnabled(accountId, true)) }
        playingShown = false
        heldShown = true
        giphyStills.put(PLAYING.url, still(moves = true), giphyStills.generation)
        giphyByteCache.put(PLAYING.url, twoFrameGif())
        mount {
            Column {
                if (playingShown) GiphyMessage(PLAYING)
                if (heldShown) GiphyMessage()
            }
        }
        awaitCondition { giphyFetches.size == 1 }
        composeRule.runOnIdle { giphyFetches.single().complete(twoFrameGif()) }
        awaitPlaying(started = 1)

        // First eviction while playing triggers one auto-reload.
        loseGiphyFile()
        awaitCondition { giphyFetches.size == 2 }
        composeRule.runOnIdle { giphyFetches.last().complete(twoFrameGif()) }
        awaitPlaying(started = 2)

        // Lose focus, evict bytes, and let another GIF take the slot before focus returns.
        composeRule.runOnIdle { focused = false }
        idleFrames()
        giphyByteCache.trimToSize(0L)
        giphyByteCache.put(PLAYING.url, twoFrameGif())
        composeRule.runOnIdle {
            playingShown = true
            focused = true
        }
        awaitPlaying(started = 3)
        awaitRetry()
        composeRule.runOnIdle { assertEquals("Queued repeat eviction must wait for a tap", 2, giphyFetches.size) }
    }

    /** Regaining automatic permission while a twice-evicted GIPHY card stays mounted must not fetch without a tap. */
    @Test
    fun aGiphyFileLostAgainDoesNotAutoFetchWhenAutomaticPermissionReturns() {
        fixture.enableAutomaticImages()
        val accountId =
            fixture.state.accounts
                .single()
                .accountIdHex
        runBlocking { assertTrue(fixture.state.remoteGiphyAutoLoadPreferences.setEnabled(accountId, true)) }
        rememberGiphy(moves = true)
        mount { GiphyMessage() }
        awaitCondition { giphyFetches.size == 1 }
        composeRule.runOnIdle { giphyFetches.single().complete(twoFrameGif()) }
        awaitPlaying(started = 1)

        loseGiphyFile()
        awaitRetry()
        runBlocking { assertTrue(fixture.state.remoteGiphyAutoLoadPreferences.setEnabled(accountId, false)) }
        idleFrames()
        runBlocking { assertTrue(fixture.state.remoteGiphyAutoLoadPreferences.setEnabled(accountId, true)) }
        idleFrames()
        composeRule.runOnIdle { assertEquals("Permission return must not auto-fetch", 1, giphyFetches.size) }
        retryButtons().assertCountEquals(1)

        verifyLostFileNeedsATap(fetched = 1, played = 1)
    }

    /** Turning off system animations or pausing downloads hides over-picture Retry after a reload fails in chat. */
    @Test
    fun disablingMotionOrPausingDownloadsHidesRetryAfterAFetchFails() {
        fixture.enableAutomaticImages()
        val accountId =
            fixture.state.accounts
                .single()
                .accountIdHex
        runBlocking { assertTrue(fixture.state.remoteGiphyAutoLoadPreferences.setEnabled(accountId, true)) }
        rememberAttachment(moves = true)
        rememberGiphy(moves = true)
        focused = true
        mount {
            Column {
                Attachment()
                AlbumTile()
                GiphyMessage()
            }
        }
        awaitCondition { fixture.calls.size == 1 && giphyFetches.size == 1 }
        composeRule.runOnIdle {
            fixture.calls.single().fail(java.io.IOException("offline"))
            giphyFetches.single().complete(null)
        }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().size == SURFACES }

        composeRule.runOnIdle { motionEnabled = false }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }

        composeRule.runOnIdle { motionEnabled = true }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().size == SURFACES }

        composeRule.runOnIdle { fixture.state.stopAutomaticAttachmentDownloads() }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }
    }

    /** An attachment GIF whose file is lost a second time shows Retry and fetches once on tap. */
    @Test
    fun anAttachmentGifLostAgainNeedsATap() = verifyAttachmentLostAgain { Attachment() }

    /** An album GIF whose file is lost a second time shows Retry and fetches once on tap. */
    @Test
    fun anAlbumGifLostAgainNeedsATap() = verifyAttachmentLostAgain { AlbumTile() }

    /** The same for an attachment GIF that already plays from its kept picture while its own load still decodes. */
    @Test
    fun anAttachmentGifThatPlaysBeforeItsLoadEndsNeedsATapWhenLostAgain() {
        verifyAttachmentLostAgain(playsBeforeLoadEnds = true) { Attachment() }
    }

    /** The same for an album GIF that already plays from its kept picture while its own load still decodes. */
    @Test
    fun anAlbumGifThatPlaysBeforeItsLoadEndsNeedsATapWhenLostAgain() {
        verifyAttachmentLostAgain(playsBeforeLoadEnds = true) { AlbumTile() }
    }

    /**
     * Plays an attachment GIF that loads by itself, loses its file again, verifies Retry appears, and confirms one tap
     * reloads it. Playback and the row's own load both look for the file, in either order, so the test fixes the order.
     */
    private fun verifyAttachmentLostAgain(
        playsBeforeLoadEnds: Boolean = false,
        surface: @Composable () -> Unit,
    ) {
        fixture.enableAutomaticImages()
        rememberAttachment(moves = true)
        // Playback does not look for the file until the window has focus.
        focused = false
        mount(surface)
        awaitCondition { fixture.calls.size == 1 }
        val firstStarts = if (playsBeforeLoadEnds) playFromTheKeptPicture() else playAfterTheLoad()

        // The mount fetch already reloaded the missing file once, so every further loss requires a tap.
        for (loss in 1..2) {
            loseAttachmentFile()
            awaitRetry()
            idleFrames()
            composeRule.runOnIdle { assertEquals("Further loss $loss must wait for a tap", loss, fixture.calls.size) }

            retryButtons().onFirst().performClick()
            awaitCondition { fixture.calls.size == loss + 1 }
            composeRule.runOnIdle { fixture.calls.last().succeed(twoFrameGif()) }
            awaitPlaying(started = firstStarts + loss)
            retryButtons().assertCountEquals(0)
        }
    }

    /** Playback misses the file while it is still being downloaded. Returns its one start. */
    private fun playAfterTheLoad(): Int {
        letRequestsArrive()
        val demandsBefore = foregroundDemandCount(fixture)
        composeRule.runOnIdle { focused = true }
        // Playback's miss restarts the row's load, which misses local/native lookups and rejoins the pending transfer.
        awaitCondition { foregroundDemandCount(fixture) > demandsBefore }
        composeRule.runOnIdle { fixture.calls.single().succeed(twoFrameGif()) }
        awaitPlaying(started = 1)
        return 1
    }

    /**
     * Playback finds the delivered file and starts from the kept picture while the row still decodes its own. That new
     * picture then takes over and playback starts once more. Returns both starts.
     */
    private fun playFromTheKeptPicture(): Int {
        val decoding = CountDownLatch(1)
        val pictureAllowed = CountDownLatch(1)
        onDecode = {
            decoding.countDown()
            pictureAllowed.await()
        }
        try {
            composeRule.runOnIdle { fixture.calls.single().succeed(twoFrameGif()) }
            awaitCondition { decoding.count == 0L }
            composeRule.runOnIdle { focused = true }
            awaitPlaying(started = 1)
        } finally {
            onDecode = {}
            pictureAllowed.countDown()
        }
        awaitPlaying(started = 2)
        return 2
    }

    /** Clears all local copies of the attachment and lets inline playback discover the missing file. */
    private fun loseAttachmentFile() {
        composeRule.runOnIdle { focused = false }
        idleFrames()
        composeRule.runOnIdle {
            fixture.evictNativeAsset(0)
            fixture.disk.clear()
        }
        runBlocking { controller.evictCachedAttachment(MESSAGE, 0) }
        composeRule.runOnIdle { focused = true }
    }

    /** While the app still looks for the file on this device, nobody knows that it is missing. */
    @Test
    fun noButtonAppearsWhileTheFileIsLookedUp() {
        val asked = CountDownLatch(1)
        fixture.onLocalAssetProbe = {
            asked.countDown()
            check(lookupsAllowed.await(WAIT_MS, TimeUnit.MILLISECONDS))
        }
        rememberAttachment(moves = true)
        mount { Attachment() }
        awaitCondition { asked.count == 0L }
        idleFrames()
        retryButtons().assertCountEquals(0)
        lookupsAllowed.countDown()
        awaitRetry()
    }

    /** With system animations turned off no GIF moves, so its file is not missed. */
    @Test
    fun noButtonAppearsWhileMotionIsOff() {
        motionEnabled = false
        verifyNoButton(moves = true)
        composeRule.runOnIdle { motionEnabled = true }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().size == SURFACES }
    }

    /** Low data mode and paused downloads stop GIFs as well. */
    @Test
    fun noButtonAppearsWhileDownloadsArePaused() {
        composeRule.runOnIdle { fixture.state.stopAutomaticAttachmentDownloads() }
        verifyNoButton(moves = true)
    }

    /** A photo is complete without its file. */
    @Test
    fun noButtonAppearsOverAPhoto() = verifyNoButton(moves = false)

    /** Mounts every surface with a kept picture, and checks that none offers Retry or fetches its file. */
    private fun verifyNoButton(moves: Boolean) {
        rememberAttachment(moves)
        rememberGiphy(moves)
        mount {
            Column {
                Attachment()
                AlbumTile()
                GiphyMessage()
            }
        }
        idleFrames()
        composeRule.onNodeWithContentDescription(string(R.string.giphy_media_preview)).assertExists()
        composeRule.onAllNodesWithContentDescription(FILE).assertCountEquals(2)
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { assertEquals(0, fixture.calls.size + giphyFetches.size) }
    }

    /** Checks the held picture, taps Retry, and delivers the one file that the tap may fetch. */
    private fun verifyOneTapFetchesOnce(
        picture: String,
        fetches: () -> Int,
        deliver: () -> Unit,
    ) {
        awaitRetry()
        idleFrames()
        composeRule.onNodeWithContentDescription(picture).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals("Nothing is fetched before a tap", 0, fetches()) }
        retryButtons().assertCountEquals(1)

        retryButtons().onFirst().performClick()
        awaitCondition { fetches() == 1 }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }
        composeRule.onNodeWithContentDescription(picture).assertIsDisplayed()
        composeRule.runOnIdle(deliver)
        awaitCondition { animations.animations.lastOrNull()?.isRunning == true }
        idleFrames()
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { assertEquals("One tap fetches once", 1, fetches()) }
    }

    /** Taps Retry on a held GIPHY message below a playing GIF, and delivers its file while the other GIF plays. */
    private fun tapGiphyWhileAnotherGifPlays() {
        rememberGiphy(moves = true)
        giphyStills.put(PLAYING.url, still(moves = true), giphyStills.generation)
        giphyByteCache.put(PLAYING.url, twoFrameGif())
        mount {
            Column {
                if (playingShown) GiphyMessage(PLAYING)
                if (heldShown) GiphyMessage()
            }
        }
        awaitPlaying(started = 1)
        composeRule.runOnIdle { heldShown = true }
        awaitRetry()
        idleFrames()
        retryButtons().assertCountEquals(1)
        composeRule.runOnIdle { assertEquals("Nothing is fetched before a tap", 0, giphyFetches.size) }

        retryButtons().onFirst().performClick()
        awaitCondition { giphyFetches.size == 1 }
        composeRule.runOnIdle { giphyFetches.single().complete(twoFrameGif()) }
        awaitCondition { giphyByteCache.get(GIPHY.url) != null }
        idleFrames()
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { assertTrue("The other GIF still plays", animations.animations.single().isRunning) }
    }

    /** Drops the GIPHY files as Android's memory signals do, and lets playback look for them again. */
    private fun loseGiphyFile() {
        composeRule.runOnIdle { focused = false }
        idleFrames()
        giphyByteCache.trimToSize(0L)
        composeRule.runOnIdle { focused = true }
    }

    /** Checks that the lost file waits for a tap, and that the tap fetches it once and starts the GIF. */
    private fun verifyLostFileNeedsATap(
        fetched: Int,
        played: Int,
    ) {
        awaitRetry()
        idleFrames()
        composeRule.runOnIdle { assertEquals("Only a tap fetches it again", fetched, giphyFetches.size) }

        retryButtons().onFirst().performClick()
        awaitCondition { giphyFetches.size == fetched + 1 }
        idleFrames()
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { giphyFetches.last().complete(twoFrameGif()) }
        awaitPlaying(started = played + 1)
        retryButtons().assertCountEquals(0)
        composeRule.runOnIdle { assertEquals("One tap fetches once", fetched + 1, giphyFetches.size) }
    }

    /** Waits until playback has begun [started] times and the last GIF still moves. */
    private fun awaitPlaying(started: Int) =
        awaitCondition {
            val all = animations.animations
            all.size == started && all.last().isRunning
        }

    /** Keeps the attachment's picture as another surface's decode does. */
    private fun rememberAttachment(moves: Boolean) =
        composeRule.runOnIdle {
            val token = controller.boundAccountRef?.let(AttachmentBodyFence::capture)
            controller.cacheDecodedStill(MESSAGE, 0, still(moves), MediaPipeline.THUMBNAIL_MAX_EDGE_PX, token)
        }

    /** Keeps the GIPHY message's picture. */
    private fun rememberGiphy(moves: Boolean) {
        giphyStills.put(GIPHY.url, still(moves), giphyStills.generation)
    }

    /** Red pixels from a file that moves or not. */
    private fun still(moves: Boolean): DecodedAttachmentPresentation.Static {
        val pixels = animations.pixels(Color.RED)
        return DecodedAttachmentPresentation.Static(pixels, animationDeferred = moves)
    }

    /** Lets a second of frames pass. */
    private fun idleFrames() {
        repeat(IDLE_FRAMES) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.waitForIdle()
    }

    /** Every Retry button on screen. */
    private fun retryButtons() = composeRule.onAllNodesWithContentDescription(string(R.string.media_tap_to_retry))

    /** Waits until the row offers Retry. */
    private fun awaitRetry() = composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isNotEmpty() }

    /** Polls [condition] on the main thread. */
    private fun awaitCondition(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            composeRule.runOnIdle(condition)
        }

    /** An app string. */
    private fun string(id: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(id)

    /** The production attachment row. */
    @Composable
    private fun Attachment() =
        MediaImageBubble(
            item = localTimelineMessage(timelineAppMessage(MESSAGE)),
            reference = GIF,
            attachmentIndex = 0,
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = {},
            mine = false,
        )

    /** The production album tile. */
    @Composable
    private fun AlbumTile(size: Dp = SMALL_TILE) =
        MediaImageGridTile(
            messageIdHex = MESSAGE,
            attachmentIndex = 0,
            reference = GIF,
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = {},
            overflowCount = 0,
            modifier = Modifier.size(size),
        )

    /** The production GIPHY row. */
    @Composable
    private fun GiphyMessage(media: RemoteGiphyMedia = GIPHY) =
        RemoteGiphyMediaBubble(
            media = media,
            footer = GiphyMessageFooter("12:34", false, MessageStatus.Sent, null, null),
            controller = controller,
            messageIdHex = MESSAGE,
            onLongPress = {},
        )

    /** Mounts [content] while [shown] is true. [focused] and [motionEnabled] say whether GIFs may play. */
    private fun mount(content: @Composable () -> Unit) {
        val window = FocusWindow { focused }
        composeRule.setContent {
            PlaybackSurroundings(window, motionEnabled) { if (shown) content() }
        }
    }

    private companion object {
        val MESSAGE = request(0).messageIdHex
        val FILE = reference(0).fileName
        val GIF = reference(0).copy(mediaType = "image/gif")
        val GIPHY = RemoteGiphyMedia("https://media.giphy.com/media/held/giphy.gif", null)
        val PLAYING = RemoteGiphyMedia("https://media.giphy.com/media/playing/giphy.gif", null)
        val SMALL_TILE = 160.dp
        const val WAIT_MS = 10_000L

        /** The attachment, the album tile and the GIPHY message. */
        const val SURFACES = 3

        /** Long enough for a row that loads by itself to show it. */
        const val IDLE_FRAMES = 60

        /** Half a second in steps, long enough for a request that a resize starts to be counted. */
        const val SETTLE_ROUNDS = 10
        const val SETTLE_STEP_MS = 50L
    }
}

/** A window that has focus while [focus] says so. */
private class FocusWindow(
    private val focus: () -> Boolean,
) : WindowInfo {
    override val isWindowFocused get() = focus()
}

/** Shows [content] with the app's theme in [window], where GIFs may move while [motionEnabled] is true. */
@Composable
private fun PlaybackSurroundings(
    window: WindowInfo,
    motionEnabled: Boolean,
    content: @Composable () -> Unit,
) {
    WhiteNoiseTheme {
        CompositionLocalProvider(
            LocalWindowInfo provides window,
            LocalSystemAnimationsEnabled provides motionEnabled,
            content = content,
        )
    }
}

/** Decodes every picture to red pixels after [beforeEach], and animates through [animations]. */
private class RedPictures(
    private val animations: InlineAnimationTestTransport,
    private val beforeEach: () -> Unit,
) : MediaDecodeTransport by animations {
    /** Red pixels. */
    override fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): Bitmap {
        beforeEach()
        return animations.pixels(Color.RED)
    }
}

/** Puts [fetches] in place of the GIPHY download and returns the way back. */
private fun replaceGiphyFetch(fetches: MutableList<CompletableDeferred<ByteArray?>>): () -> Unit {
    val field = RemoteGiphyAcquisition::class.java.getDeclaredField("fetch").apply { isAccessible = true }
    val original = field.get(giphyAcquisition)
    val replacement: suspend (RemoteGiphyMedia.ImageRequest) -> ByteArray? = {
        CompletableDeferred<ByteArray?>().also(fetches::add).await()
    }
    field.set(giphyAcquisition, replacement)
    return { field.set(giphyAcquisition, original) }
}

/** Reads how many foreground automatic loads have reached [fixture]'s download gate, including joins of active work. */
private fun foregroundDemandCount(fixture: MediaDownloadIntegrationFixture): Long {
    val gate = fixture.state.downloads.attachmentDownloadGate
    val lockField = gate.javaClass.getDeclaredField("lock").apply { isAccessible = true }
    val demandField = gate.javaClass.getDeclaredField("lastForegroundDemand").apply { isAccessible = true }
    val lock = checkNotNull(lockField.get(gate))
    return synchronized(lock) { demandField.getLong(gate) }
}
