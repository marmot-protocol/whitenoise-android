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
import dev.ipf.whitenoise.android.media.attachmentCacheAccount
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

/** How long the lock test keeps the I/O lock. Only a blocked memory publication ever waits this long. */
private const val IO_HOLD_SECONDS = 30L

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
            assertFalse(state.cacheMediaThumbnail(key, bitmap, 128, null))
            assertFalse(state.cacheMediaThumbnail(key, bitmap, 128, wrongToken))
            assertFalse(state.cacheMediaThumbnail(key, bitmap, 128, retiredToken))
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

    /** Reconciling one account with no cursor clears its disk originals while preserving another account's original. */
    @Test
    fun reconcilingAccountWithoutCursorPreservesOtherAccountsCachedOriginal() {
        MediaDownloadIntegrationFixture(diskBodyFenceAccount = ::attachmentCacheAccount).use { fixture ->
            val state = fixture.state
            val accountA = "acct-iso-a-${UUID.randomUUID()}"
            val accountB = "acct-iso-b-${UUID.randomUUID()}"
            val keyA = mediaCacheKey(accountA, "grp", "msg-a", 0)
            val keyB = mediaCacheKey(accountB, "grp", "msg-b", 0)
            val tokenA = checkNotNull(AttachmentBodyFence.capture(accountA))
            val tokenB = checkNotNull(AttachmentBodyFence.capture(accountB))
            state.diskMediaCache.put(
                keyA,
                byteArrayOf(11, 22, 33),
                state.diskMediaCache.capturePublicationToken(),
                bodyToken = tokenA,
            )
            state.diskMediaCache.put(
                keyB,
                byteArrayOf(44, 55, 66),
                state.diskMediaCache.capturePublicationToken(),
                bodyToken = tokenB,
            )

            runWithMainLooper {
                state.evictAttachmentBodies(accountB, removals = null) { true }
            }

            assertNull(state.diskMediaCache.get(keyB))
            val preserved = state.diskMediaCache.get(keyA)
            assertNotNull(preserved)
            assertTrue(checkNotNull(preserved).contentEquals(byteArrayOf(11, 22, 33)))
        }
    }

    /** Successor account's journal activates after sign-out and wipe even before the UI clears transition flags. */
    @Test
    fun successorAccountJournalActivatesAfterSignOutAndWipeTransitions() {
        MediaDownloadIntegrationFixture().use { fixture ->
            val successor = "acct-succ-${UUID.randomUUID()}"
            val accountId = "ab".repeat(32)
            val drainCount =
                java.util.concurrent.atomic
                    .AtomicInteger(0)
            val fakeMarmot =
                java.lang.reflect.Proxy.newProxyInstance(
                    dev.ipf.marmotkit.MarmotInterface::class.java.classLoader,
                    arrayOf(dev.ipf.marmotkit.MarmotInterface::class.java),
                ) { _, method, _ ->
                    if (method.name.startsWith("attachmentRemovals")) {
                        drainCount.incrementAndGet()
                        dev.ipf.marmotkit.AttachmentBodyRemovalPageFfi(emptyList(), "cursor-1", false, false)
                    } else {
                        null
                    }
                } as dev.ipf.marmotkit.MarmotInterface
            val summary =
                dev.ipf.marmotkit.AccountSummaryFfi(
                    label = successor,
                    accountIdHex = accountId,
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                )
            val state =
                WhiteNoiseAppState(
                    context = fixture.state.appContext,
                    draftStore = DraftStore(NoOpDraftPersistence),
                    accountIdHexResolver = { accountId },
                    accounts = listOf(summary),
                    activeAccountRef = successor,
                    initialMarmotRuntime = AppMarmotRuntime("/tmp/test", fakeMarmot),
                )
            try {
                state.wipeInProgress = true
                state.activatePostWipeAccount(successor, listOf(summary))
                awaitWithMainLooper { drainCount.get() >= 1 }

                state.attachmentRemovalJournal.deactivate()
                state.signOutInProgress = true
                state.scheduleAttachmentRemovalDrain(allowDuringTransition = true)
                awaitWithMainLooper { drainCount.get() >= 2 }

                state.attachmentRemovalJournal.deactivate()
                state.wipeInProgress = false
                state.signOutInProgress = false
                state.scheduleAttachmentRemovalDrain()
                awaitWithMainLooper { drainCount.get() >= 3 }
            } finally {
                state.attachmentRemovalJournal.deactivate()
                state.clearInMemoryMediaCaches()
            }
        }
    }

    /** Pumps the Robolectric Main looper until [condition] holds or times out. */
    private fun awaitWithMainLooper(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("condition did not become true within timeout", condition())
    }

    /** Main-thread memory publication never waits on an IO thread holding AttachmentBodyFence.ioLock. */
    @Test
    fun memoryPublishDoesNotBlockOnConcurrentIoFencePublication() {
        val account = "acct-nonblock-${UUID.randomUUID()}"
        val token = checkNotNull(AttachmentBodyFence.capture(account))
        val ioEntered = java.util.concurrent.CountDownLatch(1)
        val ioRelease = java.util.concurrent.CountDownLatch(1)
        val releasedByTest = AtomicBoolean(false)
        val ioThread =
            Thread {
                AttachmentBodyFence.publishFor(token, account) {
                    ioEntered.countDown()
                    releasedByTest.set(ioRelease.await(IO_HOLD_SECONDS, TimeUnit.SECONDS))
                }
            }
        ioThread.start()
        try {
            assertTrue(ioEntered.await(5, TimeUnit.SECONDS))
            var ran = false
            assertTrue(AttachmentBodyFence.publishMemoryFor(token, account) { ran = true })
            assertTrue(ran)
        } finally {
            ioRelease.countDown()
            ioThread.join(TimeUnit.SECONDS.toMillis(IO_HOLD_SECONDS))
            assertFalse(ioThread.isAlive)
        }
        assertTrue("Memory publication waited for the I/O lock", releasedByTest.get())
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
