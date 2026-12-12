package dev.ipf.whitenoise.android.share

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies overlapping destination shelf staging serializes rollback ahead of any replacement attempt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShareShelfCommitOverlapTest {
    @Test
    fun cancelledAttemptRollbackCompletesBeforeReplacementRetainsAttachments() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val files = PrivateShareFiles(context)
            val (uri, file) = files.newFile()
            file.writeBytes(byteArrayOf(1, 2, 3))
            files.finish(uri, "photo.png", "image/png", 3)
            files.leases.holdRequest(REQUEST_ID, listOf(uri))
            val payload = SharePayload("caption", listOf(uri), "image/png", importReady = true)
            val firstInCommit = CompletableDeferred<Unit>()
            val secondInCommit = CompletableDeferred<Unit>()
            try {
                val first =
                    async {
                        retainShareAtDestination(context, ACCOUNT, listOf(GROUP), payload) {
                            assertEquals(listOf(uri), files.leases.loadShelf(ACCOUNT, GROUP))
                            firstInCommit.complete(Unit)
                            awaitCancellation()
                        }
                    }
                firstInCommit.await()

                val second =
                    async {
                        retainShareAtDestination(context, ACCOUNT, listOf(GROUP), payload) {
                            secondInCommit.complete(Unit)
                            assertEquals(listOf(uri), files.leases.loadShelf(ACCOUNT, GROUP))
                            true
                        }
                    }

                assertFalse("replacement must wait for cancelled attempt's rollback", secondInCommit.isCompleted)
                first.cancelAndJoin()
                assertTrue("replacement attempt must commit after serialized rollback", second.await())
                assertTrue(secondInCommit.isCompleted)
                assertEquals(
                    "cancelled rollback must not erase replacement shelf attachments",
                    listOf(uri),
                    files.leases.loadShelf(ACCOUNT, GROUP),
                )
                assertTrue("imported attachment file must survive serialized rollback", file.isFile)
            } finally {
                files.leases.releaseRequest(REQUEST_ID)
                files.leases.saveShelf(ACCOUNT, GROUP, emptyList())
            }
        }

    private companion object {
        const val ACCOUNT = "overlap-account"
        const val GROUP = "overlap-group"
        const val REQUEST_ID = "overlap-request"
    }
}
