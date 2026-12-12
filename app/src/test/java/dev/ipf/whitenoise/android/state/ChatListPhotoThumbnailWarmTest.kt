package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.graphics.Color
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ChatListPhotoThumbnailWarmTest {
    private lateinit var fixture: MediaDownloadIntegrationFixture

    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
    }

    @After
    fun tearDown() {
        fixture.close()
    }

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
            group = conversationTimelineTestGroup().copy(groupIdHex = groupIdHex, pendingConfirmation = pendingConfirmation),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = conversationTimelineMemberSnapshot(),
            projection = row,
        )
    }
}
