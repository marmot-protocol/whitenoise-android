package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.AnimationSourceFixtures
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.mergeThumbnailUpdate
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.cacheThumbnail
import dev.ipf.whitenoise.android.state.clearPreviousAccountState
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.approveSessionGiphyIfOwned
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A GIF or WebP that scrolls away and back shows its picture from memory and still plays when it moves (#5953). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AnimatedStillReuseTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val animations = InlineAnimationTestTransport()
    private val stillDecodes = AtomicInteger()

    @Volatile
    private var holdStills = false
    private val stillsAllowed = CountDownLatch(1)

    @Volatile
    private var stillsFail = false
    private var viewerOpens = 0
    private var shown by mutableStateOf(true)
    private var focused by mutableStateOf(true)

    /** Installs a decoder that counts stills and hands out test animations. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.enableAutomaticImages()
        showInlineTestConversation(fixture.state, MediaDownloadIntegrationFixture.GROUP)
        openInlineTestChat(fixture.state)
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by animations {
                /** Counts the still and returns red pixels, or nothing while [stillsFail]. */
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap? {
                    stillDecodes.incrementAndGet()
                    check(!holdStills || stillsAllowed.await(WAIT_MS, TimeUnit.MILLISECONDS))
                    return if (stillsFail) null else animations.pixels(Color.RED)
                }
            },
        )
    }

    /** Drops every shared picture and the counting decoder. */
    @After
    fun tearDown() {
        stillsAllowed.countDown()
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        clearRemoteGiphyPickerCaches()
        giphyByteCache.trimToSize(0L)
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        fixture.close()
    }

    /** An animated GIF returns with its picture in the first frame, no new still decode, and starts playing. */
    @Test
    fun aReturningGifShowsItsPictureAndPlays() = verifyAttachmentReturn(twoFrameGif(), "image/gif", plays = true)

    /** An animated WebP behaves the same. */
    @Test
    fun aReturningAnimatedWebpShowsItsPictureAndPlays() {
        verifyAttachmentReturn(AnimationSourceFixtures.animatedWebp(), "image/webp", plays = true)
    }

    /** A WebP that doesn't move returns at once and stays still. */
    @Test
    fun aReturningStillWebpStaysStill() = verifyAttachmentReturn(stillWebp(), "image/webp", plays = false)

    /** Pixels stored without animation information never stand in for a file that may move. */
    @Test
    fun aStoredPictureOfUnknownKindIsNotShown() {
        controller.cacheThumbnail(MESSAGE, 0, animations.pixels(Color.RED))
        composeRule.mainClock.autoAdvance = false
        mount { Attachment("image/gif") }
        composeRule.onNodeWithTag(ROW).assertExists()
        composeRule.onAllNodesWithContentDescription(FILE).assertCountEquals(0)
        assertNull(MediaThumbnail(animations.pixels(Color.RED), 1).knownStill("image/webp"))
        assertNotNull(MediaThumbnail(animations.pixels(Color.RED), 1).knownStill("image/jpeg"))
    }

    /** When only the picture is left, it is shown while the file is fetched again, and then it plays. */
    @Test
    fun aRememberedGifWithoutItsFileLoadsItAgainToPlay() {
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        verifyFileIsFetchedToPlay()
    }

    /** The cache can list a file whose content is gone. The row then loads it again instead of staying still. */
    @Test
    fun aRememberedGifWhoseListedFileIsUnreadableLoadsItAgainToPlay() {
        fixture.disk.put(request(0).cacheKey(), twoFrameGif())
        fixture.reopenDisk()
        // The lookup needs the main thread too, so the test keeps that running while it waits.
        val listed = CoroutineScope(Dispatchers.IO).async { controller.hasCachedAttachmentAfterHydration(MESSAGE, 0) }
        awaitCondition { listed.isCompleted }
        assertTrue(runBlocking { listed.await() })
        val stored = File(fixture.disk.siblingCacheRoot(), "encrypted").walk().filter { it.isFile && it.length() > 0 }
        assertTrue(stored.onEach { it.writeBytes(ByteArray(1)) }.count() > 0)
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        verifyFileIsFetchedToPlay()
    }

    /** The same holds when the picture is remembered only after the row was composed without one. */
    @Test
    fun aGifRememberedAfterItsRowAppearedStillFetchesItsFile() {
        mount {
            Attachment("image/gif")
            SideEffect(::rememberMovingStill)
        }
        verifyFileIsFetchedToPlay()
    }

    /** A lookup that fails, as while the app is still starting, counts as a missing file and is not a crash. */
    @Test
    fun aRememberedGifWhoseFileLookupFailsLoadsItAgainToPlay() {
        val lookups = AtomicInteger()
        fixture.onLocalAssetProbe = { check(lookups.incrementAndGet() > FAILED_LOOKUPS) { "Not started yet" } }
        // Playback looks for the file too. Without focus it waits, so every failure reaches the row's own lookups.
        focused = false
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        verifyFileIsFetchedToPlay()
        assertTrue(lookups.get() > FAILED_LOOKUPS)
    }

    /** A transient failure in the pre-admission local read falls through to the regular resolver and fetches it. */
    @Test
    fun aRememberedGifWhoseLocalReadFailsIsFetchedToPlay() {
        val lookups = AtomicInteger()
        fixture.onLocalAssetProbe = { check(lookups.incrementAndGet() > FAILED_LOOKUPS + 1) { "Not started yet" } }
        focused = false
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        verifyFileIsFetchedToPlay()
    }

    /** A retained READY descriptor whose body cannot be read does not loop and surfaces Retry without downloading. */
    @Test
    fun aRememberedGifWhoseRetainedBodyCannotBeReadShowsRetryWithoutDownloading() {
        fixture.markRetainedBodyUnreadable(0)
        focused = true
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        awaitRetry()
        idleFrames()
        assertEquals("MDK keeps READY rows intact, so no download starts", 0, fixture.calls.size)
        assertTrue(fixture.nativeAssetReads.get() > 0)
    }

    /** A retained READY descriptor whose chunk returns available=false also settles on Retry without downloading. */
    @Test
    fun aRememberedGifWhoseRetainedChunkIsUnavailableShowsRetryWithoutDownloading() {
        fixture.markRetainedChunkUnavailable(0)
        focused = true
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        awaitRetry()
        idleFrames()
        assertEquals("MDK keeps READY rows intact, so no download starts", 0, fixture.calls.size)
        assertTrue(fixture.nativeAssetReads.get() > 0)
    }

    /** While every lookup fails nothing can be fetched. The row then waits for a tap on Retry and does not loop. */
    @Test
    fun aRememberedGifThatCannotLoadWaitsForRetry() {
        val lookups = AtomicInteger()
        val broken = AtomicBoolean(true)
        fixture.onLocalAssetProbe = {
            lookups.incrementAndGet()
            check(!broken.get()) { "Not started yet" }
        }
        focused = false
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        awaitRetry()
        val asked = lookups.get()
        idleFrames()
        assertEquals("A failed row must not keep looking", asked, lookups.get())
        assertEquals(0, fixture.calls.size)

        broken.set(false)
        retryButtons().onFirst().performClick()
        verifyFileIsFetchedToPlay()
    }

    /** A failed GIF stays tap-only when another GIF releases the single inline animation slot. */
    @Test
    fun aFailedGifDoesNotAutoFetchWhenAnotherGifReleasesTheInlineSlot() {
        var holderShown by mutableStateOf(true)
        giphyByteCache.put(GIPHY.url, twoFrameGif())
        composeRule.runOnIdle(::rememberMovingStill)
        mount {
            androidx.compose.foundation.layout.Column {
                if (holderShown) GiphyMessage()
                Attachment("image/gif")
            }
        }
        awaitPlaying(1)
        failFetch(1)
        awaitRetry()

        composeRule.runOnIdle { holderShown = false }
        idleFrames()
        composeRule.runOnIdle { assertEquals("Freeing the inline slot must not auto-retry", 1, fixture.calls.size) }
        retryButtons().assertCountEquals(1)

        retryAsFetch(2)
        composeRule.runOnIdle { fixture.calls.last().succeed(twoFrameGif()) }
        awaitCondition { animations.animations.lastOrNull()?.isRunning == true }
        retryButtons().assertCountEquals(0)
    }

    /** Offline, the picture offers Retry each time its file fails to load. Once the file arrives, the GIF plays. */
    @Test
    fun aRememberedGifWhoseFetchFailsOffersRetryUntilItPlays() {
        focused = false
        composeRule.runOnIdle(::rememberMovingStill)
        mount { Attachment("image/gif") }
        verifyRetryUntilItPlays()
    }

    /** An album tile offers the same Retry, and a tap beside it still opens the viewer. */
    @Test
    fun anAlbumGifWhoseFetchFailsOffersRetryUntilItPlays() {
        focused = false
        composeRule.runOnIdle(::rememberMovingStill)
        mount { AlbumTile(overflowCount = 0) }
        verifyRetryUntilItPlays {
            composeRule.onNodeWithTag(TILE).performTouchInput { click(Offset(1f, 1f)) }
            composeRule.runOnIdle {
                assertEquals("The picture opens the viewer", 1, viewerOpens)
                assertEquals("Only the button loads the file again", 1, fixture.calls.size)
            }
        }
    }

    /** The "+N" tile stands for the rest of its album, so it keeps its count and opens the viewer. */
    @Test
    fun theLastTileOfALongAlbumKeepsItsCountAfterAFailedFetch() {
        focused = false
        composeRule.runOnIdle(::rememberMovingStill)
        mount { AlbumTile(overflowCount = 3) }
        failFetch(1)
        idleFrames()
        composeRule.onNodeWithTag(TILE).performClick()
        composeRule.runOnIdle { assertEquals(1, viewerOpens) }
        retryButtons().assertCountEquals(0)
    }

    /** A GIF that calls itself a JPEG still plays when another surface's picture of it reaches the waiting row. */
    @Test
    fun aMislabelledGifPlaysFromAPictureAnotherSurfaceDecoded() {
        holdStills = true
        fixture.disk.put(request(0).cacheKey(), twoFrameGif())
        fixture.reopenDisk()
        mount { Attachment("image/jpeg") }
        awaitCondition { stillDecodes.get() == 1 }
        composeRule.runOnIdle(::rememberMovingStill)
        awaitPlaying(1)
        assertEquals("The row's own still is not ready yet", 1L, stillsAllowed.count)
    }

    /** Learning whether a file moves survives later writes that don't know. */
    @Test
    fun animationInformationIsKeptByLaterUpdates() {
        val pixels = animations.pixels(Color.RED)
        val known = requireNotNull(null.mergeThumbnailUpdate(pixels, 512, animated = true))
        assertEquals(true, known.animated)
        assertEquals(true, known.mergeThumbnailUpdate(pixels, 768)?.animated)
        assertNull(known.mergeThumbnailUpdate(pixels, 128))
        val unknown = requireNotNull(null.mergeThumbnailUpdate(pixels, 512))
        val learned = unknown.mergeThumbnailUpdate(pixels, 128, animated = false)
        assertEquals(false, learned?.animated)
        assertEquals(512, learned?.maxEdgePx)
    }

    /** A GIF from GIF search returns with its picture and plays, without a second still decode. */
    @Test
    fun aReturningGiphyMessageShowsItsPictureAndPlays() {
        giphyByteCache.put(GIPHY.url, twoFrameGif())
        mount { GiphyMessage() }
        awaitPlaying(1)
        assertEquals(1, stillDecodes.get())
        leaveAndReturn()
        composeRule.onNodeWithContentDescription(string(R.string.giphy_media_preview)).assertIsDisplayed()
        composeRule.mainClock.autoAdvance = true
        awaitPlaying(2)
        assertEquals(1, stillDecodes.get())
        assertEquals("Nothing is requested again", 0, fixture.calls.size)
    }

    /** Without its bytes a GIPHY picture is still shown at once. They load only with consent, and it then plays. */
    @Test
    fun aGiphyPictureWithoutItsBytesIsShownAndPlaysOnceLoadingIsAllowed() {
        val still = DecodedAttachmentPresentation.Static(animations.pixels(Color.RED), animationDeferred = true)
        giphyStills.put(GIPHY.url, still, giphyStills.generation)
        mount { GiphyMessage() }
        composeRule.onNodeWithContentDescription(string(R.string.giphy_media_preview)).assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals("Nothing is loaded without consent", 0, stillDecodes.get())
            assertEquals(0, animations.animations.size)
            giphyByteCache.put(GIPHY.url, twoFrameGif())
            approveSessionGiphyIfOwned(controller, GIPHY.url)
        }
        awaitPlaying(1)
        assertEquals(1, stillDecodes.get())
    }

    /** A GIPHY picture whose GIF fails to load offers Retry over it, and a tap on it plays the GIF. */
    @Test
    fun aGiphyPictureWhoseLoadFailsOffersRetry() {
        val still = DecodedAttachmentPresentation.Static(animations.pixels(Color.RED), animationDeferred = true)
        giphyStills.put(GIPHY.url, still, giphyStills.generation)
        mount { GiphyMessage() }
        // Playback has to look for the GIF and miss it first.
        idleFrames()
        composeRule.runOnIdle {
            stillsFail = true
            giphyByteCache.put(GIPHY.url, twoFrameGif())
            approveSessionGiphyIfOwned(controller, GIPHY.url)
        }
        awaitCondition { stillDecodes.get() == 1 }
        awaitRetry()
        composeRule.onNodeWithContentDescription(string(R.string.giphy_media_preview)).assertIsDisplayed()
        composeRule.runOnIdle {
            stillsFail = false
            giphyByteCache.put(GIPHY.url, twoFrameGif())
        }
        retryButtons().onFirst().performClick()
        awaitCondition { animations.animations.lastOrNull()?.isRunning == true }
        retryButtons().assertCountEquals(0)
    }

    /** Low memory and sign-out let go of the stills while a message still shows its own. */
    @Test
    fun clearingGiphyStillsLeavesAShownPictureUsable() {
        giphyByteCache.put(GIPHY.url, twoFrameGif())
        mount { GiphyMessage() }
        awaitPlaying(1)
        val still = requireNotNull(giphyStills.get(GIPHY.url))
        composeRule.runOnIdle { trimRemoteGiphyMemory(PresentationMemoryTrim.EMPTY) }
        assertNull(giphyStills.get(GIPHY.url))
        giphyStills.put(GIPHY.url, still, giphyStills.generation)
        composeRule.runOnIdle { clearRemoteGiphyPickerCaches() }
        assertNull(giphyStills.get(GIPHY.url))
        composeRule.waitForIdle()
        assertFalse(still.bitmap.isRecycled)
    }

    /** Remembers a full-size picture of an animated file, as another surface's decode does. */
    private fun rememberMovingStill() {
        val still = DecodedAttachmentPresentation.Static(animations.pixels(Color.RED), animationDeferred = true)
        val token = controller.captureThumbnailBodyToken()
        controller.cacheDecodedStill(MESSAGE, 0, still, MediaPipeline.THUMBNAIL_MAX_EDGE_PX, token)
    }

    /** Checks that the remembered picture is shown while its missing file is fetched, and that it then plays. */
    private fun verifyFileIsFetchedToPlay() {
        awaitCondition { fixture.calls.size == 1 }
        composeRule.onNodeWithContentDescription(FILE).assertIsDisplayed()
        composeRule.runOnIdle {
            focused = true
            fixture.calls.single().succeed(twoFrameGif())
        }
        // Playback may start from the remembered picture and again from the fetched file's own, but only one runs.
        awaitCondition {
            animations.animations.lastOrNull()?.isRunning == true && animations.animations.count { it.isRunning } == 1
        }
    }

    /**
     * Fails the first fetch, checks [afterFailure], retries while still offline, and then lets the file arrive.
     * Callers mount the row without focus, or playback would report the missing file too and load it once more.
     */
    private fun verifyRetryUntilItPlays(afterFailure: () -> Unit = {}) {
        failFetch(1)
        awaitRetry()
        composeRule.onNodeWithContentDescription(FILE).assertIsDisplayed()
        afterFailure()
        retryAsFetch(2)
        failFetch(2)
        awaitRetry()
        retryAsFetch(3)
        composeRule.onNodeWithContentDescription(FILE).assertIsDisplayed()
        composeRule.runOnIdle {
            focused = true
            fixture.calls.last().succeed(twoFrameGif())
        }
        awaitCondition { animations.animations.lastOrNull()?.isRunning == true }
        retryButtons().assertCountEquals(0)
    }

    /** Taps Retry and waits until the button is gone while the nth fetch is still running. */
    private fun retryAsFetch(count: Int) {
        retryButtons().onFirst().performClick()
        awaitCondition { fixture.calls.size == count }
        composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isEmpty() }
    }

    /** Waits for the nth fetch and fails it as a lost connection does. */
    private fun failFetch(count: Int) {
        awaitCondition { fixture.calls.size == count }
        composeRule.runOnIdle { fixture.calls.last().fail(IOException("offline")) }
    }

    /** Lets a second of frames pass. */
    private fun idleFrames() {
        repeat(IDLE_FRAMES) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.waitForIdle()
    }

    /** Every Retry button on screen, one at most. */
    private fun retryButtons() = composeRule.onAllNodesWithContentDescription(string(R.string.media_tap_to_retry))

    /** Waits until the row offers Retry. */
    private fun awaitRetry() = composeRule.waitUntil(WAIT_MS) { retryButtons().fetchSemanticsNodes().isNotEmpty() }

    /** Another account starts without the pictures the previous one decoded. */
    @Test
    fun switchingAccountsLetsGoOfGiphyPictures() {
        val still = DecodedAttachmentPresentation.Static(animations.pixels(Color.RED))
        val preview = GiphyPreview(listOf(GiphyPreviewFrame(animations.pixels(Color.RED).asImageBitmap(), 80L)))
        giphyStills.put(GIPHY.url, still, giphyStills.generation)
        GiphyPreviewLoader.sharedPreviews.put(GIPHY.url, preview, GiphyPreviewLoader.sharedPreviews.generation)
        composeRule.runOnIdle { fixture.state.clearPreviousAccountState() }
        assertNull(giphyStills.get(GIPHY.url))
        assertNull(GiphyPreviewLoader.sharedPreviews.get(GIPHY.url))
    }

    /** Shows [bytes] as an attachment, scrolls it away and back, and checks its first frame and its playback. */
    private fun verifyAttachmentReturn(
        bytes: ByteArray,
        mediaType: String,
        plays: Boolean,
    ) {
        fixture.disk.put(request(0).cacheKey(), bytes)
        fixture.reopenDisk()
        mount { Attachment(mediaType) }
        awaitCondition { controller.thumbnailEntryFor(MESSAGE, 0)?.animated == plays }
        if (plays) awaitPlaying(1)
        val picture = requireNotNull(controller.thumbnailEntryFor(MESSAGE, 0)).bitmap
        val decodes = stillDecodes.get()
        leaveAndReturn()
        composeRule.onNodeWithContentDescription(FILE).assertIsDisplayed()
        composeRule.mainClock.autoAdvance = true
        if (plays) awaitPlaying(2) else composeRule.waitForIdle()
        assertEquals("A returning picture is not decoded again", decodes, stillDecodes.get())
        assertSame(picture, controller.thumbnailEntryFor(MESSAGE, 0)?.bitmap)
        assertEquals(if (plays) 2 else 0, animations.animations.size)
        assertEquals(0, fixture.calls.size)
    }

    /** Mounts [content] while [shown] is true, in a window that allows playback while [focused] is true. */
    private fun mount(content: @Composable () -> Unit) {
        val window =
            object : WindowInfo {
                override val isWindowFocused get() = focused
            }
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalWindowInfo provides window) {
                    if (shown) Box(Modifier.testTag(ROW)) { content() }
                }
            }
        }
    }

    /** Removes the row, then stops the clock on the first frame that has it again. */
    private fun leaveAndReturn() {
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { shown = true }
        repeat(MAX_FRAMES) {
            if (composeRule.onAllNodesWithTag(ROW).fetchSemanticsNodes().isNotEmpty()) return
            composeRule.mainClock.advanceTimeByFrame()
        }
        composeRule.onNodeWithTag(ROW).assertExists()
    }

    /** The production attachment row. */
    @Composable
    private fun Attachment(mediaType: String) =
        MediaImageBubble(
            item = localTimelineMessage(timelineAppMessage(MESSAGE)),
            reference = reference(0).copy(mediaType = mediaType),
            attachmentIndex = 0,
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = {},
            mine = false,
        )

    /** The production album tile. */
    @Composable
    private fun AlbumTile(overflowCount: Int) =
        MediaImageGridTile(
            messageIdHex = MESSAGE,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "image/gif"),
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = { viewerOpens++ },
            overflowCount = overflowCount,
            modifier = Modifier.size(240.dp).testTag(TILE),
        )

    /** The production GIPHY row. */
    @Composable
    private fun GiphyMessage() =
        RemoteGiphyMediaBubble(
            media = GIPHY,
            footer = GiphyMessageFooter("12:34", false, MessageStatus.Sent, null, null),
            controller = controller,
            messageIdHex = MESSAGE,
            onLongPress = {},
        )

    /** Waits until the nth animation runs. */
    private fun awaitPlaying(count: Int) {
        awaitCondition { animations.animations.size == count && animations.animations.last().isRunning }
    }

    /** Polls [condition] on the main thread. */
    private fun awaitCondition(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            composeRule.runOnIdle(condition)
        }

    /** An app string. */
    private fun string(id: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(id)

    /** A real WebP with one frame. */
    private fun stillWebp(): ByteArray {
        val out = ByteArrayOutputStream()
        assertTrue(animations.pixels(Color.RED).compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, out))
        return out.toByteArray()
    }

    /** The token production takes before it reads an attachment's bytes. */
    private fun ConversationController.captureThumbnailBodyToken() = boundAccountRef?.let(AttachmentBodyFence::capture)

    private companion object {
        val MESSAGE = request(0).messageIdHex
        val FILE = reference(0).fileName
        val GIPHY = RemoteGiphyMedia("https://media.giphy.com/media/returning/giphy.gif", null)
        const val ROW = "returning-row"
        const val TILE = "album-tile"
        const val WAIT_MS = 10_000L

        /** One lookup for the first picture and one for the remembered one. */
        const val FAILED_LOOKUPS = 2

        /** A state change may need a frame to reach the composer before the frame that draws it. */
        const val MAX_FRAMES = 5

        /** Long enough for a row that retries by itself to show it. */
        const val IDLE_FRAMES = 60
    }
}
