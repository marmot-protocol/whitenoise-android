package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.test.core.app.ApplicationProvider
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
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.StateRecords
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Verifies first-frame rendering when opening a conversation whose most recent message carries photos:
 * frame-0 draw and pixels for L1-warm and chat-list-prewarmed chats, zero full-screen loading overlay on
 * both chat-list and non-chat-list opens, immediate L2 seed warming while the authoritative page is
 * delayed, batched native retention checks, and synchronous cached thumbhash lookups.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatOpenImageFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private val controllersToClear = mutableListOf<ConversationController>()

    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.enableAutomaticImages()
    }

    @After
    fun tearDown() {
        ConversationTranscriptDrawProbe.observer = null
        controllersToClear.forEach { controller ->
            runCatching { controller.onCleared() }.getOrElse { }
        }
        controllersToClear.clear()
        fixture.close()
    }

    @Test
    fun chatListSinglePhotoPaintsOnFrameZeroWhileAuthoritativePageIsDelayed() {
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
                holdSnapshotFrames = 6,
                expectedPixelColor = Color.MAGENTA,
            )

        assertTrue(result.hadInitialSeed)
        assertEquals(0, result.firstDrawFrame)
        assertEquals(0, result.firstPixelFrame)
        assertEquals(0, result.blankFrames)
        assertEquals(0, result.loadingOverlayFrames)
        assertEquals(0, result.bubbleSpinnerFrames)
    }

    @Test
    fun nonChatListSinglePhotoPaintsOnFrameZeroWithoutLoadingOverlay() {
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
                chatListOpen = false,
                holdSnapshotFrames = 6,
                expectedPixelColor = Color.MAGENTA,
            )

        assertTrue(result.hadInitialSeed)
        assertEquals(0, result.firstDrawFrame)
        assertEquals(0, result.firstPixelFrame)
        assertEquals(0, result.blankFrames)
        assertEquals(0, result.loadingOverlayFrames)
        assertEquals(0, result.bubbleSpinnerFrames)
    }

    @Test
    fun chatListPhotoAlbumPaintsOnFrameZeroWhileAuthoritativePageIsDelayed() {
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
                holdSnapshotFrames = 6,
                expectedPixelColor = Color.GREEN,
            )

        assertTrue(result.hadInitialSeed)
        assertEquals(0, result.firstDrawFrame)
        assertEquals(0, result.firstPixelFrame)
        assertEquals(0, result.blankFrames)
        assertEquals(0, result.loadingOverlayFrames)
        assertEquals(0, result.bubbleSpinnerFrames)
    }

    @Test
    fun coldStartChatListWarmPaintsRealPixelsOnFrameZeroWhilePageIsDelayed() {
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
                        imageRecord(msgCold, 100uL, listOf(ref10), sourceMessageIdHex = request(10).sourceMessageIdHex),
                    ),
                previewRow = previewRow,
                chatListOpen = true,
                holdSnapshotFrames = 6,
                expectedPixelColor = Color.CYAN,
            )

        assertTrue(result.hadInitialSeed)
        assertEquals(0, result.firstDrawFrame)
        assertEquals(0, result.firstPixelFrame)
        assertEquals(0, result.blankFrames)
        assertEquals(0, result.loadingOverlayFrames)
        assertEquals(0, result.bubbleSpinnerFrames)
        assertEquals(1, snapshotCalls.get())
    }

    @Test
    fun coldSinglePhotoSeedWarmsPersistedThumbnailBeforeDelayedPageArrives() {
        val msgCold = request(9).messageIdHex
        seedL2DisplayThumbnail(9, msgCold, 0, Color.CYAN)
        val snapshotCalls = AtomicInteger()
        fixture.onNativeSnapshot = { snapshotCalls.incrementAndGet() }
        val ref9 = reference(9)
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord("a9".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                        imageRecord(msgCold, 100uL, listOf(ref9), sourceMessageIdHex = request(9).sourceMessageIdHex),
                    ),
                previewRow = chatRowWithPreview(msgCold, "", ChatListAttachmentKindFfi.PHOTO, 1u),
                chatListOpen = true,
                holdSnapshotFrames = 4,
                expectedPixelColor = Color.CYAN,
            )

        assertTrue(result.hadInitialSeed)
        assertEquals(0, result.firstDrawFrame)
        assertTrue(
            "Expected seed L2 warm to paint pixels before delayed page frame 4, got ${result.firstPixelFrame}",
            result.firstPixelFrame in 0..3,
        )
        assertEquals(0, result.loadingOverlayFrames)
        assertEquals(0, result.bubbleSpinnerFrames)
        assertEquals(1, snapshotCalls.get())
    }

    @Test
    fun plainTextPreviewWithReal16ByteOpenMlsGroupIdSeedsFrameZero() {
        val msgText = "b9".repeat(32)
        val result =
            runScenario(
                records =
                    listOf(
                        timelineRecord("a4".repeat(32), 10uL, "Older text").copy(groupIdHex = GROUP),
                        timelineRecord(msgText, 100uL, "Latest plain text").copy(groupIdHex = GROUP),
                    ),
                previewRow = chatRowWithPreview(msgText, "Latest plain text", null, 0u),
                chatListOpen = true,
                holdSnapshotFrames = 6,
                expectedPixelColor = null,
            )

        assertTrue(result.hadInitialSeed)
        assertEquals(0, result.firstDrawFrame)
        assertEquals(0, result.blankFrames)
        assertEquals(0, result.loadingOverlayFrames)
    }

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

    private fun sampleBitmap(color: Int): Bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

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

    private fun hasLoadingOverlay(): Boolean =
        composeRule
            .onAllNodesWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG)
            .fetchSemanticsNodes()
            .isNotEmpty()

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

    private fun runScenario(
        records: List<TimelineMessageRecordFfi>,
        previewRow: ChatListRowFfi,
        chatListOpen: Boolean,
        holdSnapshotFrames: Int,
        expectedPixelColor: Int?,
        maxFrames: Int = 12,
    ): FirstFrameScenarioResult {
        val gate = CountDownLatch(1)
        val group = conversationTimelineTestGroup().copy(groupIdHex = GROUP, name = "Image Chat")
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        if (holdSnapshotFrames > 0) {
            subscription.beforeSnapshotReply = { gate.await(15, TimeUnit.SECONDS) }
        }
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        fixture.state.liveSubscriptionOverrides.conversation = scripted.subscriptions
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                initialChatListRow = previewRow,
                initialTimelinePreview = previewRow.lastMessage,
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        controllersToClear += controller

        var lastDraw: ConversationTranscriptDraw? = null
        ConversationTranscriptDrawProbe.observer = { lastDraw = it }

        val chat =
            ChatListItem(
                group = group,
                latest = null,
                otherMemberAccount = null,
                memberCount = 2,
                memberSnapshot = conversationTimelineMemberSnapshot(),
                projection = previewRow,
            )

        composeRule.mainClock.autoAdvance = false
        val mounted = mutableStateOf(true)
        lateinit var rootView: View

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

        var firstDrawFrame = -1
        var firstPixelFrame = -1
        var loadingOverlayFrames = 0
        var bubbleSpinnerFrames = 0
        var blankFrames = 0

        try {
            for (frame in 0 until maxFrames) {
                if (frame > 0) {
                    if (holdSnapshotFrames > 0 && frame == holdSnapshotFrames) {
                        gate.countDown()
                    }
                    Thread.sleep(16)
                    ShadowLooper.idleMainLooper()
                    composeRule.mainClock.advanceTimeByFrame()
                }
                val bmp = drawRoot(rootView)
                if (hasLoadingOverlay()) loadingOverlayFrames++
                if (hasBubbleSpinner()) bubbleSpinnerFrames++
                val draw = lastDraw
                if (firstDrawFrame == -1 && draw != null && draw.visibleItemKeys.isNotEmpty()) {
                    firstDrawFrame = frame
                }
                if (firstDrawFrame == -1) blankFrames++
                if (expectedPixelColor != null && firstPixelFrame == -1 && countMatchingPixels(bmp, expectedPixelColor) > 50) {
                    firstPixelFrame = frame
                }
                if (holdSnapshotFrames > 0 && frame == holdSnapshotFrames - 1 && !chatListOpen) {
                    composeRule.mainClock.advanceTimeBy(400L)
                    drawRoot(rootView)
                    if (hasLoadingOverlay()) loadingOverlayFrames++
                }
            }
        } finally {
            gate.countDown()
            composeRule.mainClock.autoAdvance = true
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
        }

        return FirstFrameScenarioResult(
            hadInitialSeed = controller.hadInitialTimelineSeed,
            firstDrawFrame = firstDrawFrame,
            firstPixelFrame = firstPixelFrame,
            blankFrames = blankFrames,
            loadingOverlayFrames = loadingOverlayFrames,
            bubbleSpinnerFrames = bubbleSpinnerFrames,
        )
    }

    private data class FirstFrameScenarioResult(
        val hadInitialSeed: Boolean,
        val firstDrawFrame: Int,
        val firstPixelFrame: Int,
        val blankFrames: Int,
        val loadingOverlayFrames: Int,
        val bubbleSpinnerFrames: Int,
    )

    companion object {
        private const val JPEG_COLOR_TOLERANCE = 24
    }
}
