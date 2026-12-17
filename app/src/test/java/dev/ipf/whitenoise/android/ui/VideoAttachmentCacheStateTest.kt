package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.verifiedTestPhoto
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVideoAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.invalidateVideoAttachmentCacheAfterPlaybackFailure
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVideoAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVideoAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartVideoAttachmentDownload
import dev.ipf.whitenoise.android.ui.conversation.media.videoAttachmentCacheFileForTests
import dev.ipf.whitenoise.android.ui.conversation.media.videoExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoAttachmentCacheStateTest {
    /** Files written before verification must never count as ready for playback. */
    @Test fun legacyVideoFileDoesNotBypassVerification() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }
        val legacy = File(dir, "legacy-1-1.mp4").apply { writeBytes(byteArrayOf(42)) }
        try {
            assertNull(cachedVideoAttachmentFile(context, "legacy", 1, mediaReference("video/mp4")))
        } finally {
            legacy.delete()
        }
    }

    /** MDK's verified video name and MIME survive first publication and a later disk-only hit. */
    @Test fun exportUsesVerifiedMetadataEvenAfterLosingTheInMemoryVerdict() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val reference = mediaReference("video/quicktime").copy(fileName = "clip.jpg")
            val verified =
                verifiedTestPhoto().copy(
                    kind = AttachmentKindFfi.MP4,
                    declaredMediaType = reference.mediaType,
                    fileName = "clip.mp4",
                )
            val id = "video-export"
            val cache = videoAttachmentCacheFileForTests(context, id, 0, reference)
            val lease = File(context.cacheDir, "video-export.lease").apply { writeBytes(byteArrayOf(42)) }
            cache.delete()
            try {
                val fresh =
                    materializeVideoAttachmentSource(context, id, 0, reference) {
                        AttachmentPlaintext.Lease(DiskByteCacheLease(lease), verified)
                    }
                val initial = fresh.videoExport(reference, false) { error("no lookup on first publication") }
                assertEquals("clip.mp4", initial.fileName)
                assertEquals("video/mp4", initial.mediaType)
                val hit =
                    materializeVideoAttachmentSource(context, id, 0, reference) {
                        error("cache hit must not download or copy the video again")
                    }
                assertEquals(initial, hit.videoExport(reference, false) { verified })
                val unavailable = runCatching { hit.videoExport(reference, false) { null } }.exceptionOrNull()
                assertTrue(unavailable is IOException)
            } finally {
                cache.delete()
                lease.delete()
            }
        }

    @Test fun cachedVideoFileIsFoundOnEntry() {
        val context = RuntimeEnvironment.getApplication()
        val messageId = "video-cache-hit"
        val reference = mediaReference(mediaType = "video/mp4")
        val expected =
            File(File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }, "$messageId-1-1.v2.mp4")
        expected.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(expected, cachedVideoAttachmentFile(context, messageId, 1, reference))
        assertTrue(
            shouldStartVideoAttachmentDownload(
                mine = false,
                videoAutoDownload = false,
                hasCachedAttachment = false,
                hasCachedFile = true,
            ),
        )
    }

    /** An own video still being sent from its staged file never fetches itself, whatever else would allow it. */
    @Test fun ownVideoSendingFromItsStagedFileNeverMaterializes() {
        assertTrue(
            shouldStartVideoAttachmentDownload(
                mine = true,
                videoAutoDownload = true,
                hasCachedAttachment = false,
                hasCachedFile = false,
            ),
        )
        assertFalse(
            shouldStartVideoAttachmentDownload(
                mine = true,
                videoAutoDownload = true,
                hasCachedAttachment = false,
                hasCachedFile = false,
                sendingFromStagedFile = true,
            ),
        )
    }

    @Test fun emptyVideoFileIsNotTreatedAsCached() {
        val context = RuntimeEnvironment.getApplication()
        val messageId = "video-empty-cache"
        val reference = mediaReference(mediaType = "video/webm")
        File(File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }, "$messageId-2-1.v2.webm")
            .writeBytes(byteArrayOf())
        assertNull(cachedVideoAttachmentFile(context, messageId, 2, reference))
    }

    @Test fun plaintextCacheHitStartsMaterializationWhenAutoDownloadIsOff() {
        assertTrue(
            shouldStartVideoAttachmentDownload(
                mine = false,
                videoAutoDownload = false,
                hasCachedAttachment = true,
                hasCachedFile = false,
            ),
        )
    }

    @Test fun uncachedIncomingVideoStillWaitsForUserOptInWhenAutoDownloadIsOff() {
        assertFalse(
            shouldStartVideoAttachmentDownload(
                mine = false,
                videoAutoDownload = false,
                hasCachedAttachment = false,
                hasCachedFile = false,
            ),
        )
    }

    @Test fun invalidateVideoAttachmentCacheAfterPlaybackFailure_deletesDiskBeforeEvictingPlaintext() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "video-invalidate-success"
            val reference = mediaReference(mediaType = "video/mp4")
            val cached =
                File(File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }, "$messageId-6-1.v2.mp4")
            cached.writeBytes(byteArrayOf(1, 2, 3))
            var evictCalled = false
            var diskGoneBeforeEvict = false
            invalidateVideoAttachmentCacheAfterPlaybackFailure(
                attachmentKey = AttachmentCachePublication.attachmentKey(messageId, 6, reference.sourceEpoch),
                file = cached,
            ) {
                diskGoneBeforeEvict = cachedVideoAttachmentFile(context, messageId, 6, reference) == null
                evictCalled = true
            }
            assertTrue(evictCalled)
            assertTrue(diskGoneBeforeEvict)
            assertNull(cachedVideoAttachmentFile(context, messageId, 6, reference))
        }

    @Test fun invalidateVideoAttachmentCacheAfterPlaybackFailure_stillEvictsAndFailsWhenDeleteFails() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "video-invalidate-delete-fail"
            val reference = mediaReference(mediaType = "video/mp4")
            val blocked =
                File(File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }, "$messageId-7-1.v2.mp4")
            blocked.mkdirs()
            File(blocked, "child").writeBytes(byteArrayOf(1))
            var evictCalled = false
            val failed =
                runCatching {
                    invalidateVideoAttachmentCacheAfterPlaybackFailure(
                        attachmentKey = AttachmentCachePublication.attachmentKey(messageId, 7, reference.sourceEpoch),
                        file = blocked,
                    ) { evictCalled = true }
                }
            assertTrue(failed.isFailure)
            assertTrue(failed.exceptionOrNull() is IOException)
            // A failed delete still evicts plaintext (and still surfaces the failure).
            assertTrue(evictCalled)
            assertTrue(blocked.exists())
        }

    @Test fun invalidateVideoAttachmentCacheAfterPlaybackFailure_completesEvictionWhenParentCoroutineCancelled() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "video-invalidate-noncancellable"
            val reference = mediaReference(mediaType = "video/mp4")
            val cached =
                File(File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }, "$messageId-8-1.v2.mp4")
            cached.writeBytes(byteArrayOf(1, 2))
            val evictStarted = CompletableDeferred<Unit>()
            val evictContinue = CompletableDeferred<Unit>()
            var evictFinished = false
            val job =
                launch {
                    invalidateVideoAttachmentCacheAfterPlaybackFailure(
                        attachmentKey = AttachmentCachePublication.attachmentKey(messageId, 8, reference.sourceEpoch),
                        file = cached,
                    ) {
                        evictStarted.complete(Unit)
                        evictContinue.await()
                        evictFinished = true
                    }
                }
            evictStarted.await()
            job.cancel(CancellationException("composer disposed"))
            evictContinue.complete(Unit)
            job.join()
            assertTrue(evictFinished)
            assertNull(cachedVideoAttachmentFile(context, messageId, 8, reference))
        }

    @Test fun quicktimeVideoUsesStableMovCacheSlot() {
        val context = RuntimeEnvironment.getApplication()
        val messageId = "video-quicktime-cache"
        val reference = mediaReference(mediaType = "video/quicktime")
        val expected =
            File(File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }, "$messageId-3-1.v2.mov")
        expected.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(expected, cachedVideoAttachmentFile(context, messageId, 3, reference))
    }

    @Test fun sourceEpochIsPartOfVideoCacheDestinationIdentity() {
        val context = RuntimeEnvironment.getApplication()
        val messageId = "video-epoch-identity"
        val epochOne = mediaReference(mediaType = "video/mp4", sourceEpoch = 1uL)
        val epochTwo = mediaReference(mediaType = "video/mp4", sourceEpoch = 2uL)
        val epochOneFile =
            videoAttachmentCacheFileForTests(context, messageId, 1, epochOne)
        epochOneFile.parentFile?.mkdirs()
        epochOneFile.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(epochOneFile, cachedVideoAttachmentFile(context, messageId, 1, epochOne))
        assertNull(cachedVideoAttachmentFile(context, messageId, 1, epochTwo))
        assertEquals(
            File(epochOneFile.parentFile, "$messageId-1-2.v2.mp4"),
            videoAttachmentCacheFileForTests(context, messageId, 1, epochTwo),
        )
    }

    /** A video bubble that already has a cached poster reads only duration metadata and extracts no poster frame. */
    @Test fun cachedPosterSkipsPosterFrameExtraction() {
        val bubbleSource = mainSource("ui/conversation/media/MediaVideo.kt")
        val bubbleStart = bubbleSource.indexOf("internal fun MediaVideoBubble(")
        val bubbleEnd = bubbleSource.indexOf("internal val VIDEO_PLAY_DISC_SIZE", bubbleStart)
        check(bubbleStart >= 0 && bubbleEnd > bubbleStart) {
            "Could not locate MediaVideoBubble boundaries in MediaVideo.kt; update this regression test"
        }
        val bubble = bubbleSource.substring(bubbleStart, bubbleEnd)
        assertTrue(
            "MediaVideoBubble must load posters through the shared bucket-aware rememberVideoTileLoadState",
            "rememberVideoTileLoadState(" in bubble,
        )
        val posterProbe = mainSource("ui/conversation/media/ReceivedVideoPoster.kt")
        val needsPoster = posterProbe.indexOf("val needsPoster = state.needsPosterFor(requestedMaxEdgePx)")
        val posterExtraction = posterProbe.indexOf("withContext(Dispatchers.IO)", startIndex = needsPoster)
        assertTrue(
            "ReceivedVideoPoster must decide whether it needs a poster before leaving the Compose thread",
            needsPoster >= 0 && posterExtraction > needsPoster,
        )
        assertTrue(
            "the video poster effect passes its cached-poster decision and bucket size to the probe",
            Regex("""probeVideoPoster\(\s*file,\s*needsPoster,\s*domain,\s*requestedMaxEdgePx\)""")
                .containsMatchIn(posterProbe),
        )
        assertTrue(
            "the probe forwards the same decision and bucket size to the isolated decoder while reading duration",
            Regex("""IsolatedMediaDecoder\.probe\(\s*file,\s*maxEdgePx,\s*needsPoster,\s*domain\)""")
                .containsMatchIn(posterProbe),
        )
    }

    /**
     * The in-chat video bubble keys its local-availability probe on the source epoch, as the grid tile and voice
     * bubble do, so a probe made before MDK retained the bytes is asked again once a newer epoch arrives.
     */
    @Test fun videoBubbleProbesLocalAvailabilityPerSourceEpoch() {
        val source = mainSource("ui/conversation/media/MediaVideo.kt")
        val bubble =
            source
                .substringAfter("internal fun MediaVideoBubble(")
                .substringBefore("internal fun VideoUploadIndicator(")
        assertTrue(
            "the bubble's probe must re-key on the source epoch",
            "rememberLocalAttachmentAvailability(controller, messageIdHex, attachmentIndex, Pair(pillKey, epoch))" in
                bubble,
        )
    }

    @Test fun staleEpochInvalidationDoesNotDeleteNewerEpochCacheFile() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "video-stale-epoch-callback"
            val oldEpoch = mediaReference(mediaType = "video/mp4", sourceEpoch = 1uL)
            val newEpoch = mediaReference(mediaType = "video/mp4", sourceEpoch = 2uL)
            val staleFile = videoAttachmentCacheFileForTests(context, messageId, 4, oldEpoch)
            val currentFile = videoAttachmentCacheFileForTests(context, messageId, 4, newEpoch)
            staleFile.parentFile?.mkdirs()
            currentFile.writeBytes(byteArrayOf(4, 5, 6))
            invalidateVideoAttachmentCacheAfterPlaybackFailure(
                attachmentKey = AttachmentCachePublication.attachmentKey(messageId, 4, oldEpoch.sourceEpoch),
                file = staleFile,
            ) {}
            assertFalse(staleFile.exists())
            assertEquals(currentFile, cachedVideoAttachmentFile(context, messageId, 4, newEpoch))
        }

    @Test fun samePathWaiterAwaitsActiveMaterializationDespitePartialCacheFile() =
        runTest {
            val context = RuntimeEnvironment.getApplication()
            val messageId = "video-single-flight-waiter"
            val attachmentIndex = 1
            val reference = mediaReference(mediaType = "video/mp4")
            val cacheFile =
                videoAttachmentCacheFileForTests(context, messageId, attachmentIndex, reference)
            cacheFile.parentFile?.mkdirs()
            cacheFile.delete()
            val fullBytes = ByteArray(128) { (it + 1).toByte() }
            val partialBytes = fullBytes.copyOfRange(0, 16)
            val downloadEntered = CompletableDeferred<Unit>()
            val releaseDownload = CompletableDeferred<Unit>()
            val owner =
                async(start = CoroutineStart.UNDISPATCHED) {
                    materializeVideoAttachment(
                        context = context,
                        messageIdHex = messageId,
                        attachmentIndex = attachmentIndex,
                        reference = reference,
                        resolveBytes = {
                            downloadEntered.complete(Unit)
                            releaseDownload.await()
                            fullBytes
                        },
                    )
                }
            try {
                downloadEntered.await()
                cacheFile.writeBytes(partialBytes)
                assertEquals(partialBytes.size.toLong(), cacheFile.length())
                assertEquals(cacheFile, cachedVideoAttachmentFile(context, messageId, attachmentIndex, reference))
                val waiter =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        materializeVideoAttachment(
                            context = context,
                            messageIdHex = messageId,
                            attachmentIndex = attachmentIndex,
                            reference = reference,
                            resolveBytes = { error("waiter must join the owner's flight") },
                        )
                    }
                assertFalse(
                    "same-path waiter must not return a partial cache file while materialization is in flight",
                    waiter.isCompleted,
                )
                releaseDownload.complete(Unit)
                val ownerFile = owner.await()
                val waiterFile = waiter.await()
                assertArrayEquals(fullBytes, ownerFile.readBytes())
                assertArrayEquals(fullBytes, waiterFile.readBytes())
                assertEquals(fullBytes.size.toLong(), waiterFile.length())
            } finally {
                releaseDownload.complete(Unit)
                cacheFile.delete()
            }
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
            fileName = "video",
            mediaType = mediaType,
            version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
            sourceEpoch = sourceEpoch,
            dim = null,
            thumbhash = null,
        )
}
