package dev.ipf.whitenoise.android.share

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Verifies overlapping destination shelf staging serializes rollback ahead of any replacement attempt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShareShelfCommitOverlapTest {
    @Test
    fun cancelledAttemptRollbackCompletesBeforeReplacementRetainsAttachments() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val files = PrivateShareFiles(context)
            val (uri, file, payload) = createLeasedShareFile(files)
            val firstRetained = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val secondRetained = CompletableDeferred<Unit>()
            val secondInCommit = CompletableDeferred<Unit>()
            val retainCalls = AtomicInteger(0)
            shareShelfAfterRetainHook = {
                if (retainCalls.incrementAndGet() == 1) {
                    firstRetained.complete(Unit)
                    awaitCancellation()
                } else {
                    secondRetained.complete(Unit)
                }
            }
            try {
                val first =
                    async(Dispatchers.Default) {
                        retainShareAtDestination(context, ACCOUNT, listOf(GROUP), payload) { true }
                    }
                firstRetained.await()
                assertEquals(listOf(uri), files.leases.loadShelf(ACCOUNT, GROUP))
                val second =
                    async(Dispatchers.Default) {
                        secondStarted.complete(Unit)
                        retainShareAtDestination(context, ACCOUNT, listOf(GROUP), payload) {
                            secondInCommit.complete(Unit)
                            assertEquals(listOf(uri), files.leases.loadShelf(ACCOUNT, GROUP))
                            true
                        }
                    }
                secondStarted.await()
                assertNull(
                    "replacement must block on shareDestinationCommitMutex before retaining",
                    withTimeoutOrNull(LOCK_CONTENTION_WINDOW_MS) { secondRetained.await() },
                )
                assertFalse("replacement must wait for cancelled attempt's rollback", secondInCommit.isCompleted)
                first.cancelAndJoin()
                assertTrue("replacement attempt must commit after serialized rollback", second.await())
                assertTrue(secondRetained.isCompleted)
                assertTrue(secondInCommit.isCompleted)
                assertEquals(
                    "cancelled rollback must not erase replacement shelf attachments",
                    listOf(uri),
                    files.leases.loadShelf(ACCOUNT, GROUP),
                )
                assertTrue("imported attachment file must survive serialized rollback", file.isFile)
            } finally {
                shareShelfAfterRetainHook = {}
                files.leases.releaseRequest(REQUEST_ID)
                files.leases.saveShelf(ACCOUNT, GROUP, emptyList())
            }
        }

    private fun createLeasedShareFile(files: PrivateShareFiles): Triple<android.net.Uri, java.io.File, SharePayload> {
        val (uri, file) = files.newFile()
        file.writeBytes(byteArrayOf(1, 2, 3))
        files.finish(uri, "photo.png", "image/png", 3)
        files.leases.holdRequest(REQUEST_ID, listOf(uri))
        return Triple(uri, file, SharePayload("caption", listOf(uri), "image/png", importReady = true))
    }

    private companion object {
        const val ACCOUNT = "overlap-account"
        const val GROUP = "overlap-group"
        const val REQUEST_ID = "overlap-request"
        const val LOCK_CONTENTION_WINDOW_MS = 250L
    }
}
