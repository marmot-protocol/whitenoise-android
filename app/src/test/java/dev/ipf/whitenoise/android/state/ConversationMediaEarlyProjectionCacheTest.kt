package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.acceptedPendingSummary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.uploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/** A projection arriving before upload returns must not leave an own attachment only in trim-eligible L1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationMediaEarlyProjectionCacheTest {
    /** The authoritative ciphertext tag is applied after the early echo, before retained upload bytes are released. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("LongMethod") // One ordered upload/echo/trim/reopen sequence owns all temporary resources.
    @Test
    fun earlyProjectionRegistersHostCopyWhenUploadReturns() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val root = Files.createTempDirectory("early-media-cache").toFile()
            val keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
            val disk = DiskByteCache(root, 1024L * 1024L, keyProvider)
            val state = mediaSendReconciliationAppState()
            WhiteNoiseAppState::class.java
                .getDeclaredField("diskMediaCache")
                .apply { isAccessible = true }
                .set(state, disk)
            val reference = mediaReference()
            val bytes = byteArrayOf(1, 2, 3, 4)
            val key = mediaCacheKey(ACCOUNT_REF, GROUP_ID, CONFIRMED_MESSAGE_ID, 0)
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ ->
                        val optimistic = controller.timeline.single()
                        applyProjection(controller, projectedMediaMessage(optimistic.record.recordedAt, reference))
                        assertEquals(bytes.toList(), state.cachedMediaPlaintext(key)?.toList())
                        assertFalse("an untagged echo must not publish durable bytes", disk.contains(key))
                        uploadResult(reference)
                    },
                    mediaPublisher = { _, _, _, _ -> acceptedPendingSummary() },
                )
            try {
                controller.retryMembers()
                controller.sendAttachments(
                    listOf(PendingAttachment(bytes, reference.mediaType, reference.fileName)),
                    "hello",
                )
                state.outgoingAttachmentCachePublications.await(key)
                state.trimPresentationMemory(PresentationMemoryTrim.EMPTY)
                assertNull(state.cachedMediaPlaintext(key))
                val reopened = DiskByteCache(root, 1024L * 1024L, keyProvider)
                val retained = withContext(Dispatchers.IO) { reopened.get(key) }
                assertEquals(bytes.toList(), retained?.toList())
                assertEquals(
                    CONFIRMED_MESSAGE_ID,
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                assertTrue(state.activeUploadKeys(ACCOUNT_REF, GROUP_ID).isEmpty())
            } finally {
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    root.deleteRecursively()
                    Dispatchers.resetMain()
                }
            }
        }
}
