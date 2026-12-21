package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.os.Looper
import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.PlaybackAttachmentOwner
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import dev.ipf.whitenoise.android.ui.conversation.media.sharedAttachmentOwnership
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** End-to-end eviction checks for post-reconciliation refresh, alias propagation, and fail-closed memory caches. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentDerivativeEvictionTest {
    /** Re-bumping revisions after endReconciliation lets surviving unrelated attachments reappear after cleanup. */
    @Test
    fun incrementalEvictionBumpsUiRevisionsAfterFenceReopens() {
        MediaDownloadIntegrationFixture().use { fixture ->
            val state = fixture.state
            val account = "acct-rev-${UUID.randomUUID()}"
            val removedKey = mediaCacheKey(account, "group", "removed", 0)
            val survivingKey = mediaCacheKey(account, "group", "surviving", 1)
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val token = checkNotNull(AttachmentBodyFence.capture(account))
            state.cacheMediaPlaintext(removedKey, byteArrayOf(1), token)
            state.cacheMediaPlaintext(survivingKey, byteArrayOf(2), token)
            state.cacheMediaThumbnail(survivingKey, bitmap, 128, token)

            val mediaRevisionBefore = state.mediaCacheRevision.value
            val thumbRevisionBefore = state.mediaThumbnailRevision.value
            val removal =
                AttachmentBodyRemovalFfi("group", "removed", "removed", 0u, AttachmentBodyRemovalStateFfi.REMOVED)
            runWithMainLooper { state.evictAttachmentBodies(account, listOf(removal)) { true } }

            // At least one bump during clearRemovalMemory + one bump after endReconciliation.
            assertTrue(state.mediaCacheRevision.value >= mediaRevisionBefore + 2)
            assertTrue(state.mediaThumbnailRevision.value >= thumbRevisionBefore + 2)
            assertNull(state.cachedMediaPlaintext(removedKey))
            assertNotNull(state.cachedMediaPlaintext(survivingKey))
            assertSame(bitmap, state.cachedMediaThumbnail(survivingKey))
        }
    }

    /** Display aliases discovered in persisted thumbnails also stop decoders and purge playback and transcripts. */
    @Test
    fun displayAliasFromPersistedThumbnailPropagatesToPlaybackAndTranscripts() {
        MediaDownloadIntegrationFixture().use { fixture ->
            val state = fixture.state
            val account = "acct-alias-${UUID.randomUUID()}"
            val aliasKey = mediaCacheKey(account, "group", "alias-display", 2)
            val source = DisplayThumbnailSource(aliasKey, 1uL, "a".repeat(64), "canonical-src")
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val thumbToken = state.displayThumbnails.captureGeneration(source)
            state.displayThumbnails.write(source, MediaThumbnail(bitmap, 128), thumbToken, "canonical-src")
            assertTrue(state.displayThumbnails.storedSources().any { it.attachmentKey == aliasKey })

            val playbackOwner = PlaybackAttachmentOwner(account, "group", "alias-display", "alias-display", 2)
            val bodyToken = checkNotNull(AttachmentBodyFence.capture(account))
            val slot =
                EphemeralPlaybackSlot(
                    cacheRoot = state.appContext.cacheDir,
                    directoryName = MediaCacheDirs.VOICE,
                    messageIdHex = "alias-display",
                    attachmentIndex = 2,
                    sourceEpoch = 1uL,
                    owner = playbackOwner,
                    bodyToken = bodyToken,
                )
            val entry = EphemeralPlaybackStore.beginPublication(slot, allowWhileBackgrounded = true)
            entry.file.parentFile?.mkdirs()
            entry.file.writeText("voice-alias")
            assertTrue(EphemeralPlaybackStore.commitPublication(entry))
            var decoderStopped = 0
            val detach = EphemeralPlaybackStore.onAttachmentRemoved(entry.file) { decoderStopped++ }

            val transcriptScope = VoiceTranscriptionScope(state.receivedVoiceTranscripts, account, false, "group")
            val transcriptKey = "alias-display#2#1"
            transcriptScope.registerAttachment(transcriptKey, playbackOwner)
            transcriptScope.storeResult(transcriptKey, AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "hi"))

            try {
                val removal =
                    AttachmentBodyRemovalFfi(
                        groupIdHex = "group",
                        messageIdHex = "new-display",
                        sourceMessageIdHex = "canonical-src",
                        attachmentIndex = 2u,
                        state = AttachmentBodyRemovalStateFfi.REMOVED,
                    )
                runWithMainLooper { state.evictAttachmentBodies(account, listOf(removal)) { true } }

                assertEquals(1, decoderStopped)
                assertFalse(entry.file.exists())
                assertNull(transcriptScope.result(transcriptKey))
                assertTrue(state.displayThumbnails.storedSources().none { it.attachmentKey == aliasKey })
            } finally {
                detach()
            }
        }
    }

    /** Memory cache publishers fail closed on null, wrong-account, and retired body tokens. */
    @Test
    fun memoryCachesRejectNullWrongAccountAndRetiredTokens() {
        MediaDownloadIntegrationFixture().use { fixture ->
            val state = fixture.state
            val account = "acct-mem-${UUID.randomUUID()}"
            val other = "acct-other-${UUID.randomUUID()}"
            val key = mediaCacheKey(account, "group", "msg", 0)
            val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            val wrongToken = checkNotNull(AttachmentBodyFence.capture(other))
            val retiredToken = checkNotNull(AttachmentBodyFence.capture(account))
            AttachmentBodyFence.advance(account)

            assertFalse(state.cacheMediaPlaintext(key, byteArrayOf(1), null))
            assertFalse(state.cacheMediaPlaintext(key, byteArrayOf(1), wrongToken))
            assertFalse(state.cacheMediaPlaintext(key, byteArrayOf(1), retiredToken))
            state.cacheMediaThumbnail(key, bitmap, 128, null)
            state.cacheMediaThumbnail(key, bitmap, 128, wrongToken)
            state.cacheMediaThumbnail(key, bitmap, 128, retiredToken)
            assertNull(state.cachedMediaPlaintext(key))
            assertNull(state.cachedMediaThumbnail(key))

            val freshToken = checkNotNull(AttachmentBodyFence.capture(account))
            assertTrue(state.cacheMediaPlaintext(key, byteArrayOf(5), freshToken))
            assertTrue(state.cacheMediaThumbnail(key, bitmap, 128, freshToken))
            assertNotNull(state.cachedMediaPlaintext(key))
            assertSame(bitmap, state.cachedMediaThumbnail(key))
        }
    }

    /** Thumbnail cache publishes return false when fenced and never re-mint tokens for fenced-null requests. */
    @Test
    fun thumbnailPublishReturnsFalseWhenFencedAndNeverReMintsNullRequestToken() {
        val account = "acct-thumb-ret-${UUID.randomUUID()}"
        val otherAccount = "acct-thumb-other-${UUID.randomUUID()}"
        val state =
            WhiteNoiseAppState(
                context = org.robolectric.RuntimeEnvironment.getApplication(),
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { account },
                accounts = emptyList(),
                activeAccountRef = account,
            )
        val group = StateRecords.groupRecord(groupIdHex = "aa".repeat(32), nostrGroupIdHex = "bb".repeat(32))
        val controller = ConversationController(state, group, accountRefOverride = account)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val key = mediaCacheKey(account, group.groupIdHex, "msg-thumb", 0)
        val wrongToken = checkNotNull(AttachmentBodyFence.capture(otherAccount))
        val retiredToken = checkNotNull(AttachmentBodyFence.capture(account))
        AttachmentBodyFence.advance(account)

        assertFalse(state.cacheMediaThumbnail(key, bitmap, 128, null))
        assertFalse(state.cacheMediaThumbnail(key, bitmap, 128, wrongToken))
        assertFalse(state.cacheMediaThumbnail(key, bitmap, 128, retiredToken))
        assertFalse(controller.cacheThumbnail("msg-thumb", 0, bitmap, 128, null))
        assertFalse(controller.cacheThumbnail("msg-thumb", 0, bitmap, 128, retiredToken))

        val ref =
            dev.ipf.marmotkit.MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = "a".repeat(64),
                plaintextSha256 = "b".repeat(64),
                nonceHex = "c".repeat(24),
                fileName = "photo.jpg",
                mediaType = "image/jpeg",
                version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = null,
                thumbhash = null,
            )
        assertTrue(AttachmentBodyFence.beginReconciliation(account))
        val fencedRequest =
            try {
                checkNotNull(controller.displayThumbnailRequest("msg-thumb", 0, ref))
            } finally {
                AttachmentBodyFence.endReconciliation(account)
            }
        assertNull(fencedRequest.generation.bodyToken)
        assertNull(controller.captureThumbnailBodyToken(fencedRequest))
        assertNotNull(controller.captureThumbnailBodyToken(null))

        val validToken = checkNotNull(AttachmentBodyFence.capture(account))
        assertTrue(controller.cacheThumbnail("msg-thumb", 0, bitmap, 128, validToken))
        assertSame(bitmap, state.cachedMediaThumbnail(key))
    }

    /** Missing conversation account cancels share staging cleanly instead of throwing IllegalStateException. */
    @Test
    fun nullShareAccountRefFailsClosedWithCancellationException() {
        val state =
            WhiteNoiseAppState(
                context = org.robolectric.RuntimeEnvironment.getApplication(),
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
            )
        val group = StateRecords.groupRecord(groupIdHex = "aa".repeat(32), nostrGroupIdHex = "bb".repeat(32))
        val controller = ConversationController(state, group, accountRefOverride = null)
        val failure = runCatching { controller.sharedAttachmentOwnership("msg-1") }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
    }

    /** Executes an IO-launched suspending block while pumping the Robolectric Main looper for Main.immediate hops. */
    private fun runWithMainLooper(block: suspend () -> Unit) {
        val completed = AtomicBoolean(false)
        val failure = AtomicReference<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            scope.launch {
                runCatching { block() }.onFailure(failure::set)
                completed.set(true)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!completed.get() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("eviction did not complete", completed.get())
        } finally {
            scope.cancel()
        }
        failure.get()?.let { throw it }
    }
}
