package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentWorkerForegroundTest {
    /** Explicit work is eligible while visible on S+, and still runs as ordinary work when hidden. */
    @Test
    fun onlyEligibleInteractiveWorkersPromote() {
        val interactive = AttachmentDownloadPriority.Interactive
        assertTrue(shouldPromoteAttachmentWorker(interactive, false, 30))
        assertFalse(shouldPromoteAttachmentWorker(interactive, false, 31))
        assertTrue(shouldPromoteAttachmentWorker(interactive, true, 36))
        assertFalse(shouldPromoteAttachmentWorker(AttachmentDownloadPriority.Automatic, true, 36))
    }

    /** The ledger counts the foreground card only after WorkManager confirms promotion. */
    @Test
    fun promotionCompletesBeforeTheLedgerCountsTheTransfer() =
        runTest {
            val ledger = AttachmentTransferLedger()
            assertNotNull(ledger.admitPromotedWorker(1, 0) { assertEquals(0, ledger.liveCount()) })
            assertEquals(1, ledger.liveCount())
        }

    /** Failed promotion leaves ordinary transfer ownership, with no phantom active card. */
    @Test
    fun deniedPromotionKeepsTheLedgerEmpty() =
        runTest {
            val ledger = AttachmentTransferLedger()
            assertNull(ledger.admitPromotedWorker(1, 0) { error("foreground start denied") })
            assertEquals(0, ledger.liveCount())
        }

    /** A stopped WorkManager attempt must still propagate cancellation. */
    @Test
    fun cancelledPromotionCannotStartAVisibleTransfer() =
        runTest {
            val ledger = AttachmentTransferLedger()
            val failure = CancellationException("worker stopped")
            val result = runCatching { ledger.admitPromotedWorker(1, 0) { throw failure } }
            assertEquals(failure, result.exceptionOrNull())
            assertEquals(0, ledger.liveCount())
        }
}
