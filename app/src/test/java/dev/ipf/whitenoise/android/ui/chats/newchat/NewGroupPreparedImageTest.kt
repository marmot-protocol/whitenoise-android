package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PreparedGroupImageUploadFfi
import dev.ipf.marmotkit.PreparedGroupImageUploadStateFfi
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises prepared founding-image lifecycle, cancellation, retry idempotency, and eviction recovery. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewGroupPreparedImageTest {
    private val imageA = ImageUploadDraft(byteArrayOf(1, 2, 3), "image/jpeg", null, "10x10", null)
    private val imageB = ImageUploadDraft(byteArrayOf(4, 5, 6), "image/png", null, "20x20", null)

    /** Stages and uploads a chosen photo and resolves its upload ID for Create. */
    @Test
    fun syncStagesAndUploadsImageToUploadedState() =
        runTest {
            val backend = FakePreparedImageBackend()
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)
            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), controller.state)
            assertEquals(1, backend.stageCalls.size)
            assertEquals(listOf("upload-1"), backend.uploadCalls)
            assertEquals("upload-1", controller.resolveUploadedIdForCreate(imageA))
        }

    /** Replacing a photo mid-staging cancels the stale stage and drops its late result. */
    @Test
    fun replacingImageCancelsStaleStagingAndDropsLateCompletion() =
        runTest {
            val releaseFirstStage = CompletableDeferred<PreparedGroupImageUploadFfi>()
            val backend =
                FakePreparedImageBackend(
                    stageOverride = { index -> if (index == 1) releaseFirstStage.await() else null },
                )
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)

            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Staging(imageA), controller.state)

            controller.sync(imageB)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploaded(imageB, "upload-2"), controller.state)

            releaseFirstStage.complete(uploadRecord("upload-1", PreparedGroupImageUploadStateFfi.STAGED))
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploaded(imageB, "upload-2"), controller.state)
            assertEquals(listOf("upload-2"), backend.uploadCalls)
        }

    /** Replacing a photo mid-upload cancels the stale upload and uploads the replacement. */
    @Test
    fun replacingImageCancelsStaleUploadAndUploadsReplacement() =
        runTest {
            val releaseFirstUpload = CompletableDeferred<PreparedGroupImageUploadFfi>()
            val backend =
                FakePreparedImageBackend(
                    uploadOverride = { id -> if (id == "upload-1") releaseFirstUpload.await() else null },
                )
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)

            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploading(imageA, "upload-1"), controller.state)

            controller.sync(imageB)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploaded(imageB, "upload-2"), controller.state)

            releaseFirstUpload.complete(uploadRecord("upload-1", PreparedGroupImageUploadStateFfi.UPLOADED))
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploaded(imageB, "upload-2"), controller.state)
            assertNull(controller.resolveUploadedIdForCreate(imageA))
            assertEquals("upload-2", controller.resolveUploadedIdForCreate(imageB))
        }

    /** Clearing the chosen photo cancels active work and returns the controller to idle. */
    @Test
    fun clearingImageCancelsInFlightWorkAndResetsToIdle() =
        runTest {
            val releaseUpload = CompletableDeferred<PreparedGroupImageUploadFfi>()
            val backend = FakePreparedImageBackend(uploadOverride = { releaseUpload.await() })
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)

            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploading(imageA, "upload-1"), controller.state)

            controller.sync(null)
            assertEquals(PreparedGroupImageState.Idle, controller.state)
            releaseUpload.complete(uploadRecord("upload-1", PreparedGroupImageUploadStateFfi.UPLOADED))
            runCurrent()
            assertEquals(PreparedGroupImageState.Idle, controller.state)
            assertNull(controller.resolveUploadedIdForCreate(imageA))
        }

    /** Switching accounts or disposing cancels active work and rejects late upload completions. */
    @Test
    fun accountSwitchAndDisposeCancelWorkAndDropLateResults() =
        runTest {
            var current = true
            val releaseUpload = CompletableDeferred<PreparedGroupImageUploadFfi>()
            val backend = FakePreparedImageBackend(uploadOverride = { releaseUpload.await() })
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { current }, backend)

            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploading(imageA, "upload-1"), controller.state)

            current = false
            controller.dispose()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)
            releaseUpload.complete(uploadRecord("upload-1", PreparedGroupImageUploadStateFfi.UPLOADED))
            runCurrent()
            assertNull(controller.resolveUploadedIdForCreate(imageA))
        }

    /** Retrying a failed upload reuses the durable upload ID without re-staging. */
    @Test
    fun retryUploadReusesDurableUploadIdWithoutRestaging() =
        runTest {
            var failFirst = true
            val backend =
                FakePreparedImageBackend(
                    uploadOverride = { id ->
                        if (failFirst) {
                            failFirst = false
                            throw MarmotKitException.Publish("offline")
                        }
                        uploadRecord(id, PreparedGroupImageUploadStateFfi.UPLOADED)
                    },
                    statusOverride = { id -> uploadRecord(id, PreparedGroupImageUploadStateFfi.FAILED) },
                )
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)

            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)
            assertNull(controller.resolveUploadedIdForCreate(imageA))

            controller.retryUpload()
            runCurrent()
            assertEquals(1, backend.stageCalls.size)
            assertEquals(listOf("upload-1", "upload-1"), backend.uploadCalls)
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), controller.state)
        }

    /** Retrying short-circuits with zero HTTP transfer when MDK reports UPLOADED or CONSUMED. */
    @Test
    fun retryUploadShortCircuitsWhenNativeStatusAlreadyUploadedOrConsumed() =
        runTest {
            val terminalStates =
                listOf(
                    PreparedGroupImageUploadStateFfi.UPLOADED,
                    PreparedGroupImageUploadStateFfi.CONSUMED,
                )
            for (terminalState in terminalStates) {
                var failFirst = true
                val backend =
                    FakePreparedImageBackend(
                        uploadOverride = { id ->
                            if (failFirst) {
                                failFirst = false
                                throw MarmotKitException.Publish("timeout")
                            }
                            error("should not re-upload $id when already $terminalState")
                        },
                        statusOverride = { id -> uploadRecord(id, terminalState) },
                    )
                val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)
                controller.sync(imageA)
                runCurrent()
                assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)

                controller.retryUpload()
                runCurrent()
                assertEquals(1, backend.stageCalls.size)
                assertEquals(listOf("upload-1"), backend.uploadCalls)
                assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), controller.state)
            }
        }

    /** Avoids colliding with MDK's in-flight UPLOADING reservation and promotes once finished. */
    @Test
    fun retryUploadAvoidsCollisionWhileNativeUploadingAndCreateResolvesOnceFinished() =
        runTest {
            var nativeState = PreparedGroupImageUploadStateFfi.UPLOADING
            var failInitial = true
            val backend =
                FakePreparedImageBackend(
                    uploadOverride = {
                        if (failInitial) {
                            failInitial = false
                            throw MarmotKitException.Publish("interrupted")
                        }
                        error("must not call upload while native reports UPLOADING")
                    },
                    statusOverride = { id -> uploadRecord(id, nativeState) },
                )
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)
            controller.sync(imageA)
            runCurrent()

            controller.retryUpload()
            runCurrent()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)
            assertNull(controller.resolveUploadedIdForCreate(imageA))

            // Native worker completes in the background; Create performs one fast status read and promotes it.
            nativeState = PreparedGroupImageUploadStateFfi.UPLOADED
            assertEquals("upload-1", controller.resolveUploadedIdForCreate(imageA))
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), controller.state)
        }

    /** Leaving while the last status read waits ends only that read; the photo then goes with the group itself. */
    @Test
    fun leavingDuringTheStatusReadDoesNotStopTheCreation() =
        runTest {
            val backend =
                FakePreparedImageBackend(
                    uploadOverride = { throw MarmotKitException.Publish("interrupted") },
                    statusOverride = { throw CancellationException("Group image status owner replaced") },
                )
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)
            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)
            assertNull(controller.resolveUploadedIdForCreate(imageA))
        }

    /** Re-stages cleanly when MDK reports that a previously staged upload ID was evicted. */
    @Test
    fun retryUploadRestagesWhenDurableRowWasEvicted() =
        runTest {
            var uploadAttempt = 0
            val backend =
                FakePreparedImageBackend(
                    uploadOverride = { id ->
                        uploadAttempt++
                        if (uploadAttempt == 1) {
                            throw MarmotKitException.Publish("offline")
                        }
                        if (uploadAttempt == 2) {
                            throw MarmotKitException.Publish("still offline")
                        }
                        uploadRecord(id, PreparedGroupImageUploadStateFfi.UPLOADED)
                    },
                    statusOverride = { id ->
                        if (id == "upload-1") {
                            throw MarmotKitException.InvalidMediaReference("not found")
                        }
                        uploadRecord(id, PreparedGroupImageUploadStateFfi.FAILED)
                    },
                )
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)
            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)

            // Evicted upload-1 restages as upload-2; if upload-2 fails, state tracks upload-2 (not stale upload-1).
            controller.retryUpload()
            runCurrent()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-2"), controller.state)
            assertEquals(2, backend.stageCalls.size)

            controller.retryUpload()
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-2"), controller.state)
            assertEquals(2, backend.stageCalls.size)
        }

    /** Skips speculative upload when retention is active without cancelling an already-running upload. */
    @Test
    fun retentionToggleSkipsNewUploadButKeepsAlreadyStartedUploadRunning() =
        runTest {
            val releaseUpload = CompletableDeferred<PreparedGroupImageUploadFfi>()
            val backend = FakePreparedImageBackend(uploadOverride = { releaseUpload.await() })
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)

            controller.sync(imageA, shouldStartNewUpload = false)
            runCurrent()
            assertEquals(PreparedGroupImageState.Idle, controller.state)
            assertTrue(backend.stageCalls.isEmpty())

            controller.sync(imageA, shouldStartNewUpload = true)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploading(imageA, "upload-1"), controller.state)

            // Toggling retention back on does not kill an already-running upload.
            controller.sync(imageA, shouldStartNewUpload = false)
            releaseUpload.complete(uploadRecord("upload-1", PreparedGroupImageUploadStateFfi.UPLOADED))
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), controller.state)
        }

    /** Inline fallback cancellation preserves staged upload IDs and leaves uploaded entries intact. */
    @Test
    fun cancelInFlightForInlineFallbackPreservesStagedIdAndLeavesUploadedIntact() =
        runTest {
            val releaseUpload = CompletableDeferred<PreparedGroupImageUploadFfi>()
            val backend = FakePreparedImageBackend(uploadOverride = { releaseUpload.await() })
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)

            controller.sync(imageA)
            runCurrent()
            assertEquals(PreparedGroupImageState.Uploading(imageA, "upload-1"), controller.state)

            controller.cancelInFlightForInlineFallback()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)
            releaseUpload.complete(uploadRecord("upload-1", PreparedGroupImageUploadStateFfi.UPLOADED))
            runCurrent()
            assertEquals(PreparedGroupImageState.Failed(imageA, "upload-1"), controller.state)

            // Once uploaded, cancelInFlightForInlineFallback is a no-op.
            val uploadedController =
                NewGroupPreparedImageController(this, ACCOUNT, { true }, FakePreparedImageBackend())
            uploadedController.sync(imageA)
            runCurrent()
            uploadedController.cancelInFlightForInlineFallback()
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), uploadedController.state)
        }

    /** Invalidates only confirmed missing or non-ready uploads while preserving CONSUMED or transient errors. */
    @Test
    fun invalidateUnusableUploadClearsEvictedOrNonReadyAndPreservesConsumedOrTransient() =
        runTest {
            var statusBehavior: (String) -> PreparedGroupImageUploadFfi = { id ->
                uploadRecord(id, PreparedGroupImageUploadStateFfi.CONSUMED)
            }
            val backend = FakePreparedImageBackend(statusOverride = { id -> statusBehavior(id) })
            val controller = NewGroupPreparedImageController(this, ACCOUNT, { true }, backend)
            controller.sync(imageA)
            runCurrent()

            // CONSUMED must never be cleared (preserves idempotent retry token).
            assertEquals(false, controller.invalidateUnusableUpload("upload-1"))
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), controller.state)

            // Transient error must not clear either.
            statusBehavior = { throw MarmotKitException.TransportClosed() }
            assertEquals(false, controller.invalidateUnusableUpload("upload-1"))
            assertEquals(PreparedGroupImageState.Uploaded(imageA, "upload-1"), controller.state)

            // Non-ready status downgrades to Failed(uploadId) and authorizes one-shot inline fallback.
            statusBehavior = { id -> uploadRecord(id, PreparedGroupImageUploadStateFfi.FAILED) }
            assertEquals(true, controller.invalidateUnusableUpload("upload-1"))
            assertEquals(PreparedGroupImageState.Failed(imageA, uploadId = "upload-1"), controller.state)

            // Confirmed missing/evicted record clears uploadId so retry can fall back inline.
            val evictedBackend =
                FakePreparedImageBackend(
                    statusOverride = { throw MarmotKitException.InvalidMediaReference("not found") },
                )
            val evictedController = NewGroupPreparedImageController(this, ACCOUNT, { true }, evictedBackend)
            evictedController.sync(imageA)
            runCurrent()
            assertEquals(true, evictedController.invalidateUnusableUpload("upload-1"))
            assertEquals(PreparedGroupImageState.Failed(imageA, uploadId = null), evictedController.state)
        }

    private class FakePreparedImageBackend(
        private val stageOverride: (suspend (Int) -> PreparedGroupImageUploadFfi?)? = null,
        private val uploadOverride: (suspend (String) -> PreparedGroupImageUploadFfi?)? = null,
        private val statusOverride: (suspend (String) -> PreparedGroupImageUploadFfi)? = null,
    ) : PreparedGroupImageBackend {
        val stageCalls = mutableListOf<String>()
        val uploadCalls = mutableListOf<String>()

        /** Records a fake staging call and returns the configured or default staged record. */
        override suspend fun stage(
            accountRef: String,
            plaintext: ByteArray,
            mediaType: String,
        ): PreparedGroupImageUploadFfi {
            val index = stageCalls.size + 1
            val id = "upload-$index"
            stageCalls += id
            return stageOverride?.invoke(index) ?: uploadRecord(id, PreparedGroupImageUploadStateFfi.STAGED)
        }

        /** Records a fake Blossom upload call and returns the configured or default uploaded record. */
        override suspend fun upload(
            accountRef: String,
            uploadId: String,
        ): PreparedGroupImageUploadFfi {
            uploadCalls += uploadId
            return uploadOverride?.invoke(uploadId) ?: uploadRecord(uploadId, PreparedGroupImageUploadStateFfi.UPLOADED)
        }

        /** Returns the configured or default uploaded status record for [uploadId]. */
        override suspend fun status(
            accountRef: String,
            uploadId: String,
        ): PreparedGroupImageUploadFfi {
            val default = uploadRecord(uploadId, PreparedGroupImageUploadStateFfi.UPLOADED)
            return statusOverride?.invoke(uploadId) ?: default
        }
    }

    private companion object {
        const val ACCOUNT = "alice"

        /** Builds a synthetic [PreparedGroupImageUploadFfi] record for unit tests. */
        fun uploadRecord(
            uploadId: String,
            state: PreparedGroupImageUploadStateFfi,
        ): PreparedGroupImageUploadFfi =
            PreparedGroupImageUploadFfi(
                uploadId = uploadId,
                state = state,
                attemptCount = 0u,
                lastErrorKind = null,
                groupIdHex = null,
            )
    }
}
