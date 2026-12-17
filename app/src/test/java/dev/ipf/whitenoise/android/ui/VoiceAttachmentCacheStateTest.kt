package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.isEphemeralPlaybackFileName
import dev.ipf.whitenoise.android.ui.conversation.media.VoicePresentationAttachmentKey
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVoiceAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.shouldInvalidateVoiceAttachmentCache
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartVoiceAttachmentDownload
import dev.ipf.whitenoise.android.ui.conversation.media.voicePlaybackKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceAttachmentCacheStateTest {
    private companion object {
        private const val TEST_HANG_GUARD_MS = 30_000L
        private const val PATH_SERIALIZATION_PROBE_MS = 200L
    }

    /**
     * An audio file larger than the voice directory's budget, as a large send through Files is, still materializes
     * for playback from its lease, complete.
     */
    @Test fun audioLargerThanTheVoiceBudgetMaterializesForPlayback() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val leaseDirectory = File(context.cacheDir, MediaCacheDirs.NATIVE_ATTACHMENT_LEASES).apply { mkdirs() }
            val source = File(leaseDirectory, "large-audio.lease")
            val audioBytes = AttachmentPlaintextCache.VOICE_MAX_DIRECTORY_BYTES + 1L
            RandomAccessFile(source, "rw").use { it.setLength(audioBytes) }
            try {
                val file =
                    materializeVoiceAttachmentSource(context, "voice-large", 0, mediaReference("audio/mpeg")) {
                        AttachmentPlaintext.Lease(DiskByteCacheLease(source))
                    }
                assertEquals(audioBytes, file.length())
                assertTrue(isEphemeralPlaybackFileName(file.name))
                assertFalse("voice-large" in file.name)
                EphemeralPlaybackStore.forgetFile(file)
                file.delete()
            } finally {
                source.delete()
            }
        }

    /** Legacy metadata-named files on disk must never count as ready for playback. */
    @Test fun legacyVoiceFileDoesNotBypassVerification() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.cacheDir, MediaCacheDirs.VOICE).apply { mkdirs() }
        val legacy = File(dir, "legacy-1-1.m4a").apply { writeBytes(byteArrayOf(42)) }
        val legacyV2 = File(dir, "legacy-1-1.v2.m4a").apply { writeBytes(byteArrayOf(42)) }
        try {
            assertNull(cachedVoiceAttachmentFile(context, "legacy", 1, mediaReference("audio/mp4")))
        } finally {
            legacy.delete()
            legacyV2.delete()
        }
    }

    /** A live materialized voice file is found on entry under a randomized metadata-free name. */
    @Test fun cachedVoiceFileIsFoundOnEntry() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "voice-cache-hit"
            val reference = mediaReference(mediaType = "audio/mp4")
            val expected =
                materializeVoiceAttachmentSource(context, messageId, 1, reference) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            try {
                assertTrue(isEphemeralPlaybackFileName(expected.name))
                assertFalse(messageId in expected.name)
                assertEquals(expected, cachedVoiceAttachmentFile(context, messageId, 1, reference))
                assertTrue(
                    shouldStartVoiceAttachmentDownload(
                        mine = false,
                        audioAutoDownload = false,
                        hasCachedAttachment = false,
                        hasCachedFile = true,
                    ),
                )
            } finally {
                EphemeralPlaybackStore.forgetFile(expected)
                expected.delete()
            }
        }

    /** Zero-byte ephemeral voice files are treated as uncached and pruned from lookup. */
    @Test fun emptyVoiceFileIsNotTreatedAsCached() {
        val context = RuntimeEnvironment.getApplication()
        val messageId = "voice-empty-cache"
        val reference = mediaReference(mediaType = "audio/aac")
        val slot = EphemeralPlaybackSlot(context.cacheDir, MediaCacheDirs.VOICE, messageId, 2, reference.sourceEpoch)
        val entry = EphemeralPlaybackStore.beginPublication(slot)
        entry.file.parentFile!!.mkdirs()
        entry.file.writeBytes(byteArrayOf())
        assertTrue(EphemeralPlaybackStore.commitPublication(entry))
        try {
            assertNull(cachedVoiceAttachmentFile(context, messageId, 2, reference))
        } finally {
            EphemeralPlaybackStore.forgetFile(entry.file)
            entry.file.delete()
        }
    }

    @Test fun plaintextCacheHitStartsMaterializationWhenAutoDownloadIsOff() {
        assertTrue(
            shouldStartVoiceAttachmentDownload(
                mine = false,
                audioAutoDownload = false,
                hasCachedAttachment = true,
                hasCachedFile = false,
            ),
        )
    }

    @Test fun uncachedIncomingClipStillWaitsForUserOptInWhenAutoDownloadIsOff() {
        assertFalse(
            shouldStartVoiceAttachmentDownload(
                mine = false,
                audioAutoDownload = false,
                hasCachedAttachment = false,
                hasCachedFile = false,
            ),
        )
    }

    /** Prepare failure triggers cache invalidation and clears the seeded voice file. */
    @Test fun playbackPrepareFailureInvalidatesSeededCachedVoiceFile() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "voice-corrupt-cache"
            val reference = mediaReference(mediaType = "audio/mp4")
            val cached =
                materializeVoiceAttachmentSource(context, messageId, 3, reference) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            assertEquals(cached, cachedVoiceAttachmentFile(context, messageId, 3, reference))
            assertTrue(shouldInvalidateVoiceAttachmentCache(VoicePlaybackController.PlaybackStartResult.PrepareFailed))
            cached.delete()
            assertNull(cachedVoiceAttachmentFile(context, messageId, 3, reference))
        }

    @Test fun focusDenialDoesNotInvalidateCachedVoiceFile() {
        assertFalse(shouldInvalidateVoiceAttachmentCache(VoicePlaybackController.PlaybackStartResult.FocusDenied))
    }

    /** Guards source epoch as part of the in-memory ephemeral voice slot identity. */
    @Test fun sourceEpochIsPartOfVoiceCacheDestinationIdentity() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "voice-epoch-identity"
            val epochOne = mediaReference(mediaType = "audio/mp4", sourceEpoch = 1uL)
            val epochTwo = mediaReference(mediaType = "audio/mp4", sourceEpoch = 2uL)
            val epochOneFile =
                materializeVoiceAttachmentSource(context, messageId, 1, epochOne) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            try {
                assertEquals(epochOneFile, cachedVoiceAttachmentFile(context, messageId, 1, epochOne))
                assertNull(cachedVoiceAttachmentFile(context, messageId, 1, epochTwo))
            } finally {
                EphemeralPlaybackStore.forgetFile(epochOneFile)
                epochOneFile.delete()
            }
        }

    /** Guards source epoch as part of playback identity so stale callbacks cannot match replacements. */
    @Test fun sourceEpochIsPartOfVoicePlaybackIdentity() {
        val messageId = "voice-playback-epoch-identity"
        val epochOneKey = voicePlaybackKey(messageId, 1, 1uL)
        val epochTwoKey = voicePlaybackKey(messageId, 1, 2uL)
        assertEquals("$messageId#1#1", epochOneKey)
        assertEquals("$messageId#1#2", epochTwoKey)
        assertFalse("a stale playback callback must not match a newer attachment revision", epochOneKey == epochTwoKey)
    }

    /** Proves replacement owners serialize one path but retry after the previous owner's failure. */
    @Test fun samePathDifferentOwnersSerializeBeforeIndependentRetry() {
        runBlocking {
            withTimeout(TEST_HANG_GUARD_MS) {
                val attachment = ownerFlightAttachment("voice-owner-retry")
                val firstOwner = Any()
                val secondOwner = Any()
                val firstEntered = CompletableDeferred<Unit>()
                val secondEntered = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val releaseSecond = CompletableDeferred<Unit>()
                val recoveredBytes = ByteArray(128) { (it + 1).toByte() }
                val first =
                    startOwnerFlight(
                        attachment,
                        firstOwner,
                        firstEntered,
                        releaseFirst,
                    ) { error("first owner released") }
                var second: Deferred<Result<File>>? = null
                try {
                    firstEntered.await()
                    val replacement =
                        startOwnerFlight(
                            attachment,
                            secondOwner,
                            secondEntered,
                            releaseSecond,
                        ) { AttachmentPlaintext.Bytes(recoveredBytes) }
                    second = replacement
                    assertNull(
                        "the replacement resolver must wait for the active path owner",
                        withTimeoutOrNull(PATH_SERIALIZATION_PROBE_MS) { secondEntered.await() },
                    )
                    assertFalse("the replacement owner must remain suspended", replacement.isCompleted)
                    releaseFirst.complete(Unit)
                    assertEquals("first owner released", first.await().exceptionOrNull()?.message)
                    secondEntered.await()
                    assertFalse("the replacement retains its independent retry", replacement.isCompleted)
                    releaseSecond.complete(Unit)
                    assertArrayEquals(recoveredBytes, replacement.await().getOrThrow().readBytes())
                } finally {
                    withContext(NonCancellable) {
                        releaseFirst.complete(Unit)
                        releaseSecond.complete(Unit)
                        runCatching { first.await() }
                        second?.let { runCatching { it.await() } }
                        attachment.cleanup()
                    }
                }
            }
        }
    }

    /** Proves a replacement owner reuses the first owner's complete publication without resolving again. */
    @Test fun samePathDifferentOwnersReuseCompletedPublication() {
        runBlocking {
            withTimeout(TEST_HANG_GUARD_MS) {
                val attachment = ownerFlightAttachment("voice-owner-success")
                val firstEntered = CompletableDeferred<Unit>()
                val secondEntered = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val releaseSecond = CompletableDeferred<Unit>()
                val publishedBytes = ByteArray(128) { (it + 1).toByte() }
                val first =
                    startOwnerFlight(attachment, Any(), firstEntered, releaseFirst) {
                        AttachmentPlaintext.Bytes(publishedBytes)
                    }
                var second: Deferred<Result<File>>? = null
                try {
                    firstEntered.await()
                    val replacement =
                        startOwnerFlight(attachment, Any(), secondEntered, releaseSecond) {
                            error("replacement owner must reuse the completed publication")
                        }
                    second = replacement
                    assertNull(
                        "the replacement resolver must wait for the active path owner",
                        withTimeoutOrNull(PATH_SERIALIZATION_PROBE_MS) { secondEntered.await() },
                    )
                    assertFalse(
                        "the replacement owner must not return before publication completes",
                        replacement.isCompleted,
                    )
                    releaseFirst.complete(Unit)
                    val firstFile = first.await().getOrThrow()
                    val secondFile = replacement.await().getOrThrow()
                    assertFalse(
                        "the replacement owner must not resolve an already-published path",
                        secondEntered.isCompleted,
                    )
                    assertEquals(firstFile, secondFile)
                    assertArrayEquals(publishedBytes, firstFile.readBytes())
                    assertArrayEquals(publishedBytes, secondFile.readBytes())
                } finally {
                    withContext(NonCancellable) {
                        releaseFirst.complete(Unit)
                        releaseSecond.complete(Unit)
                        runCatching { first.await() }
                        second?.let { runCatching { it.await() } }
                        attachment.cleanup()
                    }
                }
            }
        }
    }

    /** Starts one owner-scoped source load and holds its chosen result behind [release]. */
    private fun CoroutineScope.startOwnerFlight(
        attachment: OwnerFlightAttachment,
        owner: Any,
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
        sourceAfterRelease: () -> AttachmentPlaintext,
    ): Deferred<Result<File>> =
        async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                materializeVoiceAttachmentSource(
                    context = attachment.context,
                    messageIdHex = attachment.messageId,
                    attachmentIndex = attachment.attachmentIndex,
                    reference = attachment.reference,
                    materializationOwner = owner,
                    resolveSource = {
                        entered.complete(Unit)
                        release.await()
                        sourceAfterRelease()
                    },
                )
            }
        }

    /** Stable slot fixture shared by two deliberately distinct presentation owners. */
    private data class OwnerFlightAttachment(
        val context: android.content.Context,
        val messageId: String,
        val attachmentIndex: Int,
        val reference: MediaAttachmentReferenceFfi,
    ) {
        val slot =
            EphemeralPlaybackSlot(
                context.cacheDir,
                MediaCacheDirs.VOICE,
                messageId,
                attachmentIndex,
                reference.sourceEpoch,
                reference.ciphertextSha256,
            )

        /** Detaches and deletes any seeded ephemeral file for this test slot. */
        fun cleanup() {
            EphemeralPlaybackStore.detachForInvalidation(slot)?.delete()
        }
    }

    /** Creates one absent voice-cache slot for an owner-replacement materialization test. */
    private fun ownerFlightAttachment(prefix: String): OwnerFlightAttachment {
        val attachment =
            OwnerFlightAttachment(
                context = RuntimeEnvironment.getApplication(),
                messageId = prefix,
                attachmentIndex = 1,
                reference = mediaReference(mediaType = "audio/mp4"),
            )
        attachment.cleanup()
        return attachment
    }

    /** Proves a waiter cannot accept a partial file while the owner publishes the same slot. */
    @Test fun samePathWaiterAwaitsActiveMaterializationDespitePartialCacheFile() {
        runBlocking {
            withTimeout(TEST_HANG_GUARD_MS) {
                val context = RuntimeEnvironment.getApplication()
                val messageId = "voice-single-flight-waiter"
                val attachmentIndex = 1
                val reference = mediaReference(mediaType = "audio/mp4")
                val slot =
                    EphemeralPlaybackSlot(
                        context.cacheDir,
                        MediaCacheDirs.VOICE,
                        messageId,
                        attachmentIndex,
                        reference.sourceEpoch,
                        reference.ciphertextSha256,
                    )
                EphemeralPlaybackStore.detachForInvalidation(slot)?.delete()
                val fullBytes = ByteArray(128) { (it + 1).toByte() }
                val partialBytes = fullBytes.copyOfRange(0, 16)
                val downloadEntered = CompletableDeferred<Unit>()
                val releaseDownload = CompletableDeferred<Unit>()
                val owner =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        materializeVoiceAttachmentSource(
                            context = context,
                            messageIdHex = messageId,
                            attachmentIndex = attachmentIndex,
                            reference = reference,
                            resolveSource = {
                                downloadEntered.complete(Unit)
                                releaseDownload.await()
                                AttachmentPlaintext.Bytes(fullBytes)
                            },
                        )
                    }
                try {
                    downloadEntered.await()
                    val partialEntry = EphemeralPlaybackStore.beginPublication(slot)
                    partialEntry.file.parentFile!!.mkdirs()
                    partialEntry.file.writeBytes(partialBytes)
                    assertTrue(EphemeralPlaybackStore.commitPublication(partialEntry))
                    assertEquals(partialBytes.size.toLong(), partialEntry.file.length())
                    assertEquals(
                        partialEntry.file,
                        cachedVoiceAttachmentFile(context, messageId, attachmentIndex, reference),
                    )
                    val waiter =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            materializeVoiceAttachmentSource(
                                context = context,
                                messageIdHex = messageId,
                                attachmentIndex = attachmentIndex,
                                reference = reference,
                                resolveSource = { error("waiter must join the owner's flight") },
                            )
                        }
                    val earlyWaiterFile = withTimeoutOrNull(100) { waiter.await() }
                    releaseDownload.complete(Unit)
                    val ownerFile = owner.await()
                    if (earlyWaiterFile != null) {
                        fail("same-path waiter must not return a partial cache file while materialization is in flight")
                    }
                    val waiterFile = waiter.await()
                    assertArrayEquals(fullBytes, ownerFile.readBytes())
                    assertArrayEquals(fullBytes, waiterFile.readBytes())
                    assertEquals(fullBytes.size.toLong(), waiterFile.length())
                } finally {
                    releaseDownload.complete(Unit)
                    EphemeralPlaybackStore.detachForInvalidation(slot)?.delete()
                }
            }
        }
    }

    /** Guards sibling Compose identity across attachment insertion, removal, and replacement. */
    @Test fun voicePresentationAttachmentIdentityDistinguishesSiblingsAndRevisions() {
        val first = VoicePresentationAttachmentKey("message", 0, 1uL)
        val bubbleSource = bubbleContentBlocksSource()
        val renderer = bubbleSource.readText() + bubbleSource.resolveSibling("PendingVoiceAttachments.kt").readText()
        assertEquals(first, VoicePresentationAttachmentKey("message", 0, 1uL))
        assertFalse(first == VoicePresentationAttachmentKey("message", 1, 1uL))
        assertFalse(first == VoicePresentationAttachmentKey("message", 0, 2uL))
        assertFalse(first == VoicePresentationAttachmentKey("replacement", 0, 1uL))
        assertEquals(
            "confirmed and pending sibling loops must both include attachment identity",
            2,
            Regex("""key\(presentationOwner, attachmentKey\)""").findAll(renderer).count(),
        )
    }

    private fun mediaReference(
        mediaType: String,
        sourceEpoch: ULong = 1uL,
    ): MediaAttachmentReferenceFfi =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "",
            plaintextSha256 = "",
            nonceHex = "",
            fileName = "voice",
            mediaType = mediaType,
            version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
            sourceEpoch = sourceEpoch,
            dim = null,
            thumbhash = null,
        )

    private fun bubbleContentBlocksSource(): File = mainSourceFile("ui/conversation/messages/BubbleContentBlocks.kt")
}
