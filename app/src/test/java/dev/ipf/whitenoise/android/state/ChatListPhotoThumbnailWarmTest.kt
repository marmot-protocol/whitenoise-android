package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.graphics.Color
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.StoredDisplayThumbnail
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

/** Chat-list L2 photo-thumbnail warming: target selection, retention checks and dedupe of repeated schedules. */
@RunWith(RobolectricTestRunner::class)
class ChatListPhotoThumbnailWarmTest {
    /** Fixture owning the app state and persistent thumbnail store. */
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Opens a fresh fixture for each case. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
    }

    /** Closes the fixture. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** A retained persisted thumbnail reaches L1 through exactly one native retention snapshot. */
    @Test
    fun warmsRetainedPersistedThumbnailIntoL1InSingleNativeSnapshot() =
        runBlocking {
            val req = request(0)
            seedPersistedThumbnail(fixtureIndex = 0, messageIdHex = req.messageIdHex, attachmentIndex = 0)
            fixture.setNativePhase(0, AttachmentTransferStateFfi.READY)
            val snapshotCalls = AtomicInteger()
            fixture.onNativeSnapshot = { snapshotCalls.incrementAndGet() }

            val item = photoChatListItem(req.groupIdHex, req.messageIdHex, attachmentCount = 1u)
            fixture.state.warmChatListPhotoPreviewThumbnails(MediaDownloadIntegrationFixture.ACCOUNT, listOf(item))

            val key = mediaCacheKey(MediaDownloadIntegrationFixture.ACCOUNT, req.groupIdHex, req.messageIdHex, 0)
            assertNotNull(fixture.state.cachedMediaThumbnailEntry(key, requestedMaxEdgePx = 0))
            assertEquals(1, snapshotCalls.get())
        }

    /** A cleaned attachment's persisted thumbnail is rejected and never published to L1. */
    @Test
    fun rejectsCleanedAttachmentWithoutPublishingToL1() =
        runBlocking {
            val req = request(1)
            seedPersistedThumbnail(fixtureIndex = 1, messageIdHex = req.messageIdHex, attachmentIndex = 0)
            fixture.setNativePhase(1, AttachmentTransferStateFfi.CLEANED_BY_SETTING)

            val item = photoChatListItem(req.groupIdHex, req.messageIdHex, attachmentCount = 1u)
            fixture.state.warmChatListPhotoPreviewThumbnails(MediaDownloadIntegrationFixture.ACCOUNT, listOf(item))

            val key = mediaCacheKey(MediaDownloadIntegrationFixture.ACCOUNT, req.groupIdHex, req.messageIdHex, 0)
            assertNull(fixture.state.cachedMediaThumbnailEntry(key, requestedMaxEdgePx = 0))
        }

    /** A cancellation after a read decoded its bitmap recycles that bitmap instead of leaving it to GC. */
    @Test
    fun cancelledStoredThumbnailReadRecyclesAlreadyDecodedBitmaps() =
        runBlocking {
            val req = request(0)
            seedPersistedThumbnail(fixtureIndex = 0, messageIdHex = req.messageIdHex, attachmentIndex = 0)
            val key = mediaCacheKey(MediaDownloadIntegrationFixture.ACCOUNT, GROUP, req.messageIdHex, 0)
            val decoded = mutableListOf<StoredDisplayThumbnail>()

            val cancelled =
                runCatching {
                    val read = { attachmentKey: String ->
                        if (attachmentKey == CANCELLING_KEY) throw CancellationException("account switched")
                        fixture.thumbnails.readStoredByAttachmentKey(attachmentKey)?.also { decoded += it }
                    }
                    fixture.state.readStoredWarmThumbnails(listOf(key, CANCELLING_KEY), read) { it }
                }.exceptionOrNull()

            assertTrue(cancelled is CancellationException)
            assertEquals(1, decoded.size)
            assertTrue(
                decoded
                    .single()
                    .thumbnail.bitmap.isRecycled,
            )
        }

    /** Pending, expired and non-photo previews are skipped and the target count stays bounded. */
    @Test
    fun skipsPendingExpiredAndNonPhotoPreviewsAndBoundsTargetCount() {
        val validItems =
            (0 until 10).map { idx ->
                val groupHex = "%032x".format(idx + 1)
                val msgHex = "%064x".format(idx + 1)
                photoChatListItem(groupHex, msgHex, attachmentCount = 3u)
            }
        val pendingItem =
            photoChatListItem("aa".repeat(16), "b1".repeat(32), attachmentCount = 1u, pendingConfirmation = true)
        val expiredItem =
            photoChatListItem("ab".repeat(16), "b2".repeat(32), attachmentCount = 1u, retentionExpiresAt = 50uL)
        val videoItem =
            photoChatListItem(
                "ac".repeat(16),
                "b3".repeat(32),
                attachmentCount = 1u,
                kind = ChatListAttachmentKindFfi.VIDEO,
            )

        val targets =
            fixture.state.selectChatListPhotoWarmTargets(
                accountRef = MediaDownloadIntegrationFixture.ACCOUNT,
                visibleItems = listOf(pendingItem, expiredItem, videoItem) + validItems,
                nowSeconds = 100uL,
            )

        assertTrue(targets.none { it.groupIdHex in setOf("aa".repeat(16), "ab".repeat(16), "ac".repeat(16)) })
        assertEquals(12, targets.size)
        assertEquals(4, targets.map { it.groupIdHex }.distinct().size)
    }

    /** A preview the user hid with "Delete for me" is never a chat-list warm target, in any hex case. */
    @Test
    fun hiddenPreviewYieldsNoWarmTarget() =
        runBlocking {
            val messageId = "ab".repeat(32)
            val item = photoChatListItem(GROUP, messageId, attachmentCount = 2u)
            assertEquals(2, selectTargets(item).size)

            val account = MediaDownloadIntegrationFixture.ACCOUNT
            assertTrue(fixture.state.hideMessageForMe(account, GROUP, messageId.uppercase()))

            assertTrue(selectTargets(item).isEmpty())
        }

    /** A finished warm no longer suppresses identical targets, while an active warm still dedupes them. */
    @Test
    fun finishedWarmDoesNotSuppressTheSameTargetsAndActiveWarmStillDedupes() =
        runBlocking {
            val state = ChatListPhotoThumbnailWarmState()
            val scope = CoroutineScope(Dispatchers.Unconfined)
            val launches = AtomicInteger()
            val release = CompletableDeferred<Unit>()
            val signature = listOf("a", "b")

            assertTrue(
                state.launchIfChanged(scope, signature) {
                    launches.incrementAndGet()
                    release.await()
                },
            )
            assertFalse(state.launchIfChanged(scope, listOf("a", "b")) { launches.incrementAndGet() })
            assertFalse(state.launchIfChanged(scope, emptyList()) { launches.incrementAndGet() })
            release.complete(Unit)
            checkNotNull(state.job).join()

            assertTrue(state.launchIfChanged(scope, listOf("a", "b")) { launches.incrementAndGet() })
            assertEquals(2, launches.get())
        }

    /** Selects the chat-list warm targets of [item] for the fixture account. */
    private fun selectTargets(item: ChatListItem) =
        fixture.state.selectChatListPhotoWarmTargets(
            accountRef = MediaDownloadIntegrationFixture.ACCOUNT,
            visibleItems = listOf(item),
            nowSeconds = 100uL,
        )

    /** Persists an encrypted L2 display thumbnail for the fixture attachment without touching L1. */
    private fun seedPersistedThumbnail(
        fixtureIndex: Int,
        messageIdHex: String,
        attachmentIndex: Int,
    ) {
        val ref = reference(fixtureIndex)
        val req = request(fixtureIndex)
        val key =
            mediaCacheKey(
                MediaDownloadIntegrationFixture.ACCOUNT,
                GROUP,
                messageIdHex,
                attachmentIndex,
            )
        val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val source = DisplayThumbnailSource(key, ref.sourceEpoch, ref.ciphertextSha256, req.sourceMessageIdHex)
        runBlocking(Dispatchers.IO) {
            fixture.thumbnails.write(
                source,
                MediaThumbnail(bmp, MediaPipeline.THUMBNAIL_MAX_EDGE_PX),
                fixture.thumbnails.captureGeneration(source),
            )
        }
        assertNull(fixture.state.cachedMediaThumbnailEntry(key, requestedMaxEdgePx = 0))
    }

    /** Builds a chat-list row whose latest message is a photo preview. */
    private fun photoChatListItem(
        groupIdHex: String,
        messageIdHex: String,
        attachmentCount: UInt,
        kind: ChatListAttachmentKindFfi = ChatListAttachmentKindFfi.PHOTO,
        pendingConfirmation: Boolean = false,
        retentionExpiresAt: ULong? = null,
    ): ChatListItem {
        val preview =
            StateRecords.chatListPreview(
                messageIdHex = messageIdHex,
                sender = "22".repeat(32),
                plaintext = "",
                kind = 9uL,
                timelineAt = 100uL,
                retentionSeconds = if (retentionExpiresAt != null) 60uL else null,
                retentionExpiresAt = retentionExpiresAt,
                attachmentKind = kind,
                attachmentCount = attachmentCount,
                deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
            )
        val row =
            StateRecords.chatListRow(
                groupIdHex = groupIdHex,
                pendingConfirmation = pendingConfirmation,
                lastMessage = preview,
            )
        return ChatListItem(
            group =
                conversationTimelineTestGroup().copy(
                    groupIdHex = groupIdHex,
                    pendingConfirmation = pendingConfirmation,
                ),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = conversationTimelineMemberSnapshot(),
            projection = row,
        )
    }
}

/** A key whose read cancels the batch, as an account switch would mid-read. */
private const val CANCELLING_KEY = "cancelling-key"
