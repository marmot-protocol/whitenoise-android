package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.Thumbhash
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.cacheMediaThumbnail
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.state.warmChatListPhotoPreviewThumbnails
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Verifies that the first visible transcript contains the positioned history, including warmed photo pixels.
 * Also covers thumbnail warming while history loads, batched retention checks, and cached thumbhash lookups.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatOpenImageFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Fixture owning the app state, native stand-ins and persistent thumbnail store. */
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Controllers started by scenarios, cleared after each test. */
    private val controllersToClear = mutableListOf<ConversationController>()

    /** Opens a fixture with automatic image downloads enabled. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.enableAutomaticImages()
    }

    /** Detaches the draw probe, clears controllers and closes the fixture. */
    @After
    fun tearDown() {
        ConversationTranscriptDrawProbe.observer = null
        controllersToClear.forEach { controller ->
            runCatching { controller.onCleared() }.getOrElse { }
        }
        controllersToClear.clear()
        fixture.close()
    }

    /** A memory-cached photo appears on the same draw as the first page. */
    @Test
    fun chatListSinglePhotoPaintsOnFirstAuthoritativeDraw() {
        val msg0 = request(0).messageIdHex
        seedL1Thumbnail(msg0, 0, Color.MAGENTA)
        val ref0 = reference(0)
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord("a1".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                        imageRecord(msg0, 100uL, listOf(ref0)),
                    ),
                previewRow = chatRowWithPreview(msg0, "", ChatListAttachmentKindFfi.PHOTO, 1u),
                chatListOpen = true,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = Color.MAGENTA,
            )

        result.assertPhotoOnFirstDraw(earliestFrame = HELD_FRAMES)
    }

    /** An already loaded single-message chat paints its cached photo immediately. */
    @Test
    fun loadedSinglePhotoPaintsOnFrameZeroWithoutLoadingOverlay() {
        val msg0 = request(0).messageIdHex
        seedL1Thumbnail(msg0, 0, Color.MAGENTA)
        val ref0 = reference(0)
        val result =
            runScenario(
                records = listOf(imageRecord(msg0, 100uL, listOf(ref0))),
                previewRow = chatRowWithPreview(msg0, "", ChatListAttachmentKindFfi.PHOTO, 1u),
                chatListOpen = false,
                holdSnapshotFrames = 0,
                expectedPixelColor = Color.MAGENTA,
            )

        assertEquals(0, result.firstDrawFrame)
        result.assertPhotoOnFirstDraw(earliestFrame = 0)
    }

    /** A cached photo album paints on its first authoritative draw. */
    @Test
    fun chatListPhotoAlbumPaintsOnFirstAuthoritativeDraw() {
        val msgAlbum = request(1).messageIdHex
        seedL1Thumbnail(msgAlbum, 0, Color.GREEN)
        seedL1Thumbnail(msgAlbum, 1, Color.BLUE)
        seedL1Thumbnail(msgAlbum, 2, Color.RED)
        val albumRefs = listOf(reference(1), reference(2), reference(3))
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord("a2".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                        imageRecord(msgAlbum, 100uL, albumRefs, caption = "Trip photos"),
                    ),
                previewRow = chatRowWithPreview(msgAlbum, "Trip photos", ChatListAttachmentKindFfi.PHOTO, 3u),
                chatListOpen = true,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = Color.GREEN,
            )

        result.assertPhotoOnFirstDraw(earliestFrame = HELD_FRAMES)
    }

    /** Chat-list prewarming supplies real pixels on the first authoritative draw using one native snapshot. */
    @Test
    fun coldStartChatListWarmSuppliesPixelsOnFirstAuthoritativeDraw() {
        val msgCold = request(10).messageIdHex
        seedL2DisplayThumbnail(10, msgCold, 0, Color.CYAN)
        val snapshotCalls = AtomicInteger()
        fixture.onNativeSnapshot = { snapshotCalls.incrementAndGet() }
        val ref10 = reference(10)
        val previewRow = chatRowWithPreview(msgCold, "", ChatListAttachmentKindFfi.PHOTO, 1u)
        val group = conversationTimelineTestGroup().copy(groupIdHex = GROUP, name = "Image Chat")
        val chatItem =
            ChatListItem(
                group = group,
                latest = null,
                otherMemberAccount = null,
                memberCount = 2,
                memberSnapshot = conversationTimelineMemberSnapshot(),
                projection = previewRow,
            )
        composeRule.runOnUiThread {
            runBlocking {
                fixture.state.warmChatListPhotoPreviewThumbnails(
                    MediaDownloadIntegrationFixture.ACCOUNT,
                    listOf(chatItem),
                )
            }
        }
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord("aa".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                        imageRecord(
                            msgCold,
                            100uL,
                            listOf(ref10),
                            sourceMessageIdHex = request(10).sourceMessageIdHex,
                        ),
                    ),
                previewRow = previewRow,
                chatListOpen = true,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = Color.CYAN,
            )

        result.assertPhotoOnFirstDraw(earliestFrame = HELD_FRAMES)
        assertEquals(1, snapshotCalls.get())
    }

    /** A preview starts warming the persisted thumbnail while the authoritative page is held. */
    @Test
    fun coldSinglePhotoWarmsPersistedThumbnailBeforeDelayedPageArrives() {
        val msgCold = request(9).messageIdHex
        seedL2DisplayThumbnail(9, msgCold, 0, Color.CYAN)
        val key = mediaCacheKey(MediaDownloadIntegrationFixture.ACCOUNT, GROUP, msgCold, 0)
        val snapshotCalls = AtomicInteger()
        fixture.onNativeSnapshot = { snapshotCalls.incrementAndGet() }
        val ref9 = reference(9)
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord("a9".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                        imageRecord(
                            msgCold,
                            100uL,
                            listOf(ref9),
                            sourceMessageIdHex = request(9).sourceMessageIdHex,
                        ),
                    ),
                previewRow = chatRowWithPreview(msgCold, "", ChatListAttachmentKindFfi.PHOTO, 1u),
                chatListOpen = true,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = Color.CYAN,
            ) { frame, _ ->
                if (frame == HELD_FRAMES - 1) {
                    composeRule.waitUntil(timeoutMillis = 5_000) {
                        composeRule.runOnUiThread {
                            fixture.state.cachedMediaThumbnailEntry(key, requestedMaxEdgePx = 0) != null
                        }
                    }
                }
            }

        result.assertPhotoOnFirstDraw(earliestFrame = HELD_FRAMES)
        assertEquals(1, snapshotCalls.get())
    }

    /** The first visible transcript shows the latest message and its neighbors from the same page. */
    @Test
    fun chatListFirstPaintIncludesNeighboringMessagesWhenThePageIsDelayed() {
        val olderId = "a4".repeat(32)
        val neighborId = "a5".repeat(32)
        val latestId = "b9".repeat(32)
        val latest = "Latest plain text"
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord(olderId, 10uL, "Older text"),
                        timelineRecord(neighborId, 20uL, "Neighboring text"),
                        timelineRecord(latestId, 100uL, latest),
                    ).map { it.copy(groupIdHex = GROUP) },
                previewRow = chatRowWithPreview(latestId, latest, null, 0u),
                chatListOpen = true,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = null,
            ) { frame, draw ->
                if (frame < HELD_FRAMES) {
                    assertTrue(
                        "Transcript painted before the initial page replied on frame $frame: $draw",
                        draw == null,
                    )
                    composeRule.onAllNodesWithText(latest).assertCountEquals(0)
                }
            }

        assertTrue("No transcript drew after the initial page replied", result.firstDrawFrame >= HELD_FRAMES)
        assertTrue(result.firstVisibleKeys.containsAll(listOf("msg:$latestId", "msg:$neighborId", "msg:$olderId")))
        assertEquals(0, result.loadingOverlayFrames)
    }

    /** Opened from outside Chats, a held page shows the delayed loading indicator, never the lone preview. */
    @Test
    fun openFromOutsideChatsShowsTheLoadingIndicatorUntilThePageArrives() {
        val ids = listOf("a7".repeat(32), "a8".repeat(32), "bb".repeat(32))
        val latest = "Latest shared text"
        var overlayFramesWhileHeld = 0
        val result =
            runScenario(
                records =
                    listOf("Older text", "Neighboring text", latest).mapIndexed { index, text ->
                        timelineRecord(ids[index], (index + 1).toULong(), text).copy(groupIdHex = GROUP)
                    },
                previewRow = chatRowWithPreview(ids.last(), latest, null, 0u),
                chatListOpen = false,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = null,
            ) { frame, draw ->
                if (frame < HELD_FRAMES) {
                    assertTrue("Transcript painted before the page replied on frame $frame: $draw", draw == null)
                    if (hasLoadingOverlay()) overlayFramesWhileHeld++
                } else if (draw != null) {
                    assertFalse("The indicator must leave with the first draw on frame $frame", hasLoadingOverlay())
                }
            }

        assertTrue("The indicator must appear once its delay has passed", overlayFramesWhileHeld > 0)
        assertTrue("No transcript drew after the initial page replied", result.firstDrawFrame >= HELD_FRAMES)
        assertTrue(result.firstVisibleKeys.containsAll(ids.map { "msg:$it" }))
    }

    /** A delayed page whose newest message supersedes the preview first draws at its newest edge. */
    @Test
    fun delayedOverflowingPageDrawsAtItsNewestEdgeImmediately() {
        val msgText = "c1".repeat(32)
        val newerId = "c2".repeat(32)
        val older = (0 until 40).map { timelineRecord("%064x".format(it + 1), 10uL + it.toULong(), "Older $it") }
        val preview = timelineRecord(msgText, 100uL, "Preview text")
        val latest = listOf(preview, timelineRecord(newerId, 200uL, "Newer arrival"))
        val result =
            runScenario(
                records = (older + latest).map { it.copy(groupIdHex = GROUP) },
                previewRow = chatRowWithPreview(msgText, "Preview text", null, 0u),
                chatListOpen = true,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = null,
            )

        assertTrue("No transcript drew after the initial page replied", result.firstDrawFrame >= HELD_FRAMES)
        assertTrue(
            "The first draw must show the newest edge",
            result.firstVisibleKeys.containsAll(listOf("msg:$newerId", "msg:$msgText")),
        )
        assertEquals(result.firstDrawFrame, result.blankFrames)
    }

    /** A captioned photo shows its caption on the first authoritative draw. */
    @Test
    fun captionedPhotoRendersCaptionOnFirstAuthoritativeDraw() {
        val msgCaption = request(1).messageIdHex
        seedL1Thumbnail(msgCaption, 0, Color.GREEN)
        var captionOnFirstDraw: Boolean? = null
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord("a5".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                        imageRecord(msgCaption, 100uL, listOf(reference(1)), caption = SEED_CAPTION),
                    ),
                previewRow = chatRowWithPreview(msgCaption, SEED_CAPTION, ChatListAttachmentKindFfi.PHOTO, 1u),
                chatListOpen = true,
                holdSnapshotFrames = HELD_FRAMES,
                expectedPixelColor = Color.GREEN,
            ) { _, draw ->
                if (captionOnFirstDraw == null && draw?.visibleItemKeys?.isNotEmpty() == true) {
                    captionOnFirstDraw = hasText(SEED_CAPTION)
                }
            }

        result.assertPhotoOnFirstDraw(earliestFrame = HELD_FRAMES)
        assertEquals("The caption must be visible with the photo", true, captionOnFirstDraw)
    }

    /**
     * An authoritative reference can legitimately have sourceEpoch 0 (an imeta fallback).
     * It must offer Download once the page arrives, even though its matching preview did not offer it.
     */
    @Test
    fun authoritativeEpochZeroReferenceOffersDownloadAfterInitialPage() {
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, false)
        val msg0 = request(0).messageIdHex
        val epochZeroRef = reference(0).copy(sourceEpoch = 0uL)
        assertEquals(0uL, epochZeroRef.sourceEpoch)
        var downloadOffered = false
        runScenario(
            records =
                listOf(
                    timelineRecord("a6".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                    imageRecord(msg0, 100uL, listOf(epochZeroRef)),
                ),
            previewRow = chatRowWithPreview(msg0, "", ChatListAttachmentKindFfi.PHOTO, 1u),
            chatListOpen = true,
            holdSnapshotFrames = HELD_FRAMES,
            expectedPixelColor = null,
        ) { frame, _ ->
            downloadOffered = hasDownloadAction()
            if (frame < HELD_FRAMES) assertTrue("The preview must not offer Download", !downloadOffered)
        }

        assertTrue("The authoritative bubble must offer Download", downloadOffered)
    }

    /** The cached thumbhash decode returns the same bitmap synchronously after the first decode. */
    @Test
    fun thumbhashCacheReturnsSameImageBitmapSynchronouslyAfterFirstDecode() {
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        for (y in 0 until 32) {
            for (x in 0 until 32) {
                bmp.setPixel(x, y, Color.rgb(x * 8, y * 8, 180))
            }
        }
        val th = checkNotNull(Thumbhash.encodeFromBitmap(bmp))
        val first = Thumbhash.decodeToImageBitmapCached(th)
        val second = Thumbhash.cachedImageBitmap(th)
        assertNotNull(first)
        assertSame(first, second)
    }

    /** Returns a solid-color square bitmap. */
    private fun sampleBitmap(color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(SAMPLE_EDGE_PX, SAMPLE_EDGE_PX, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return bitmap
    }

    /** Caches a solid-color thumbnail in L1 for one attachment of the message. */
    private fun seedL1Thumbnail(
        messageIdHex: String,
        attachmentIndex: Int,
        color: Int,
    ) {
        val key = mediaCacheKey(MediaDownloadIntegrationFixture.ACCOUNT, GROUP, messageIdHex, attachmentIndex)
        composeRule.runOnUiThread {
            fixture.state.cacheMediaThumbnail(key, sampleBitmap(color), MediaPipeline.THUMBNAIL_MAX_EDGE_PX)
        }
    }

    /** Writes a solid-color encrypted L2 display thumbnail for one attachment and marks it retained. */
    private fun seedL2DisplayThumbnail(
        index: Int,
        messageIdHex: String,
        attachmentIndex: Int,
        color: Int,
    ) {
        val ref = reference(index)
        val req = request(index)
        fixture.setNativePhase(index, AttachmentTransferStateFfi.READY)
        val key = mediaCacheKey(MediaDownloadIntegrationFixture.ACCOUNT, GROUP, messageIdHex, attachmentIndex)
        val source = DisplayThumbnailSource(key, ref.sourceEpoch, ref.ciphertextSha256, req.sourceMessageIdHex)
        runBlocking(Dispatchers.IO) {
            fixture.thumbnails.write(
                source,
                MediaThumbnail(sampleBitmap(color), MediaPipeline.THUMBNAIL_MAX_EDGE_PX),
                fixture.thumbnails.captureGeneration(source),
            )
        }
    }

    /** Draws the root view into a bitmap with the transcript draw probe armed. */
    private fun drawRoot(view: View): Bitmap {
        lateinit var bitmap: Bitmap
        composeRule.runOnUiThread {
            if (view.width > 0 && view.height > 0) {
                bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                val done = ConversationTranscriptDrawProbe.beginRootDraw()
                view.draw(Canvas(bitmap))
                done?.invoke()
            } else {
                bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
        }
        return bitmap
    }

    /** True when any node, merged or not, shows [text]. */
    private fun hasText(text: String): Boolean =
        composeRule
            .onAllNodesWithText(text, substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /** True when an image bubble currently offers its tap-to-download action. */
    private fun hasDownloadAction(): Boolean {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val label = context.getString(R.string.media_tap_to_download)
        return composeRule
            .onAllNodesWithContentDescription(label, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()
    }

    /** True while the full-screen initial loading overlay is in the semantics tree. */
    private fun hasLoadingOverlay(): Boolean =
        composeRule
            .onAllNodesWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /** True while any bubble shows a downloading or opening indicator. */
    private fun hasBubbleSpinner(): Boolean {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val downloading = context.getString(R.string.media_downloading)
        val opening = context.getString(R.string.media_opening)
        val downloadingNodes =
            composeRule.onAllNodesWithContentDescription(downloading, useUnmergedTree = true).fetchSemanticsNodes()
        val openingNodes =
            composeRule.onAllNodesWithContentDescription(opening, useUnmergedTree = true).fetchSemanticsNodes()
        return downloadingNodes.isNotEmpty() || openingNodes.isNotEmpty()
    }

    /** Counts pixels within the JPEG tolerance of [targetColor]. */
    private fun countMatchingPixels(
        bitmap: Bitmap,
        targetColor: Int,
    ): Int {
        val tr = Color.red(targetColor)
        val tg = Color.green(targetColor)
        val tb = Color.blue(targetColor)
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                val px = bitmap.getPixel(x, y)
                val diff = abs(Color.red(px) - tr) + abs(Color.green(px) - tg) + abs(Color.blue(px) - tb)
                if (diff <= JPEG_COLOR_TOLERANCE) count++
            }
        }
        return count
    }

    /** Builds an authoritative image timeline record for [refs] with an optional caption. */
    private fun imageRecord(
        messageIdHex: String,
        timelineAt: ULong,
        refs: List<MediaAttachmentReferenceFfi>,
        caption: String = "",
        sourceMessageIdHex: String? = null,
    ): TimelineMessageRecordFfi =
        timelineRecord(messageIdHex, timelineAt, caption).copy(
            groupIdHex = GROUP,
            sourceMessageIdHex = sourceMessageIdHex,
            media = MessageAttachments.acceptedOutcomes(refs),
        )

    /** Builds a chat-list row whose last message is the given preview. */
    private fun chatRowWithPreview(
        messageIdHex: String,
        plaintext: String,
        attachmentKind: ChatListAttachmentKindFfi?,
        attachmentCount: UInt,
    ): ChatListRowFfi =
        StateRecords.chatListRow(
            groupIdHex = GROUP,
            groupName = "Image Chat",
            unreadCount = 0uL,
            hasUnread = false,
            lastMessage =
                StateRecords.chatListPreview(
                    messageIdHex = messageIdHex,
                    sender = "33".repeat(32),
                    senderDisplayName = "Peer",
                    plaintext = plaintext,
                    kind = 9uL,
                    timelineAt = 100uL,
                    attachmentKind = attachmentKind,
                    attachmentCount = attachmentCount,
                    deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                ),
        )

    /**
     * Opens the conversation, steps frames while the page is held, and tallies draw, pixel, overlay and spinner
     * frames. [onFrame] runs after each frame is sampled with the transcript draw that frame painted, if any.
     */
    private fun runScenario(
        records: List<TimelineMessageRecordFfi>,
        previewRow: ChatListRowFfi,
        chatListOpen: Boolean,
        holdSnapshotFrames: Int,
        expectedPixelColor: Int?,
        onFrame: (Int, ConversationTranscriptDraw?) -> Unit = { _, _ -> },
    ): FirstFrameScenarioResult {
        val gate = CountDownLatch(1)
        val group = conversationTimelineTestGroup().copy(groupIdHex = GROUP, name = "Image Chat")
        val controller = scenarioController(records, previewRow, group, gate.takeIf { holdSnapshotFrames > 0 })
        if (holdSnapshotFrames == 0) awaitConversationCondition { controller.hasPublishedAuthoritativeTimeline }
        var lastDraw: ConversationTranscriptDraw? = null
        ConversationTranscriptDrawProbe.observer = { lastDraw = it }
        composeRule.mainClock.autoAdvance = false
        val mounted = mutableStateOf(true)
        val tally =
            FrameTally { bmp ->
                expectedPixelColor != null && countMatchingPixels(bmp, expectedPixelColor) > MIN_MATCHING_PIXELS
            }
        try {
            val rootView = mountConversation(controller, previewRow, group, chatListOpen, mounted)
            for (frame in 0 until MAX_FRAMES) {
                if (frame > 0) advanceScenarioFrame(release = gate.takeIf { frame == holdSnapshotFrames })
                if (holdSnapshotFrames > 0 && frame == holdSnapshotFrames - 1) {
                    composeRule.mainClock.advanceTimeBy(LOADING_OVERLAY_DELAY_MILLIS)
                }
                // Reset so a frame that records no transcript draw cannot reuse the previous frame's result.
                lastDraw = null
                val bmp = drawRoot(rootView)
                tally.sample(frame, bmp, lastDraw, hasLoadingOverlay(), hasBubbleSpinner())
                onFrame(frame, lastDraw)
            }
        } finally {
            gate.countDown()
            composeRule.mainClock.autoAdvance = true
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
        }
        return tally.result()
    }

    /** A started controller whose first page waits on [hold] when given, seeded from [previewRow]. */
    private fun scenarioController(
        records: List<TimelineMessageRecordFfi>,
        previewRow: ChatListRowFfi,
        group: AppGroupRecordFfi,
        hold: CountDownLatch?,
    ): ConversationController {
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        if (hold != null) subscription.beforeSnapshotReply = { hold.await() }
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        fixture.state.liveSubscriptionOverrides.conversation = scripted.subscriptions
        return ConversationController(
            appState = fixture.state,
            initialGroup = group,
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            initialChatListRow = previewRow,
            initialTimelinePreview = previewRow.lastMessage,
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
        ).also { controllersToClear += it }
    }

    /** Mounts the production conversation screen while [mounted] is true and returns its root view. */
    private fun mountConversation(
        controller: ConversationController,
        previewRow: ChatListRowFfi,
        group: AppGroupRecordFfi,
        chatListOpen: Boolean,
        mounted: MutableState<Boolean>,
    ): View {
        val chat =
            ChatListItem(
                group = group,
                latest = null,
                otherMemberAccount = null,
                memberCount = 2,
                memberSnapshot = conversationTimelineMemberSnapshot(),
                projection = previewRow,
            )
        var rootView: View? = null
        composeRule.setContent {
            rootView = LocalView.current
            if (mounted.value) {
                WhiteNoiseTheme {
                    ConversationScreen(
                        appState = fixture.state,
                        chat = chat,
                        controller = controller,
                        onBack = {},
                        chatListOpen = chatListOpen,
                    )
                }
            }
        }
        return checkNotNull(rootView)
    }

    /** Releases [release] when given, then advances one wall-clock and Compose frame. */
    private fun advanceScenarioFrame(release: CountDownLatch?) {
        release?.countDown()
        Thread.sleep(FRAME_MILLIS)
        ShadowLooper.idleMainLooper()
        composeRule.mainClock.advanceTimeByFrame()
    }

    /** Accumulates per-frame draw, pixel, overlay and spinner observations for one scenario. */
    private class FrameTally(
        private val pixelsMatch: (Bitmap) -> Boolean,
    ) {
        var firstDrawFrame = -1
        var firstVisibleKeys = emptyList<Any>()
        var firstPixelFrame = -1
        var loadingOverlayFrames = 0
        var bubbleSpinnerFrames = 0
        var blankFrames = 0

        /** Records one frame's transcript draw, pixel match, loading overlay and bubble spinner. */
        fun sample(
            frame: Int,
            bmp: Bitmap,
            draw: ConversationTranscriptDraw?,
            loadingOverlay: Boolean,
            bubbleSpinner: Boolean,
        ) {
            if (loadingOverlay) loadingOverlayFrames++
            if (bubbleSpinner) bubbleSpinnerFrames++
            if (draw == null || draw.visibleItemKeys.isEmpty()) {
                blankFrames++
            } else if (firstDrawFrame == -1) {
                firstDrawFrame = frame
                firstVisibleKeys = draw.visibleItemKeys
            }
            if (firstPixelFrame == -1 && pixelsMatch(bmp)) firstPixelFrame = frame
        }

        /** Snapshots the frame counts and initial placement. */
        fun result() =
            FirstFrameScenarioResult(
                firstDrawFrame = firstDrawFrame,
                firstVisibleKeys = firstVisibleKeys,
                firstPixelFrame = firstPixelFrame,
                blankFrames = blankFrames,
                loadingOverlayFrames = loadingOverlayFrames,
                bubbleSpinnerFrames = bubbleSpinnerFrames,
            )
    }

    /** Per-scenario frame tallies; frame indexes are -1 when never reached. */
    private data class FirstFrameScenarioResult(
        val firstDrawFrame: Int,
        val firstVisibleKeys: List<Any>,
        val firstPixelFrame: Int,
        val blankFrames: Int,
        val loadingOverlayFrames: Int,
        val bubbleSpinnerFrames: Int,
    ) {
        /** Checks the first visible history already contains the cached photo. */
        fun assertPhotoOnFirstDraw(earliestFrame: Int) {
            assertTrue("Unexpected first transcript draw on frame $firstDrawFrame", firstDrawFrame >= earliestFrame)
            assertEquals("Cached pixels must appear on the first visible frame", firstDrawFrame, firstPixelFrame)
            assertEquals("The transcript must remain visible after its first draw", firstDrawFrame, blankFrames)
            assertEquals(0, loadingOverlayFrames)
            assertEquals(0, bubbleSpinnerFrames)
        }
    }

    /** Shared constants for captions, pixel matching and frame pacing. */
    companion object {
        private const val SEED_CAPTION = "Trip photos"
        private const val JPEG_COLOR_TOLERANCE = 24
        private const val MIN_MATCHING_PIXELS = 50
        private const val HELD_FRAMES = 6
        private const val MAX_FRAMES = 16
        private const val SAMPLE_EDGE_PX = 128
        private const val FRAME_MILLIS = 16L
        private const val LOADING_OVERLAY_DELAY_MILLIS = 400L
    }
}
