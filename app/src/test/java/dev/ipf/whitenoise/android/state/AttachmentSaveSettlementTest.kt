package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settling an account's Saves refuses new ones for that account only, and admits Saves again once it returns. */
class AttachmentSaveSettlementTest {
    @Test
    fun aSaveStartedWhileTheAccountSettlesIsRefused() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val running =
                launch(Dispatchers.Default) {
                    runCatching {
                        AttachmentSaveSettlement.track(WIPED) {
                            started.complete(Unit)
                            withContext(NonCancellable) { finish.await() }
                        }
                    }
                }
            started.await()
            val settlement = launch(Dispatchers.Default) { AttachmentSaveSettlement.settle(WIPED) }
            withTimeout(TIMEOUT_MS) { while (!AttachmentSaveSettlement.isSettling(WIPED)) yield() }

            val refused = runCatching { AttachmentSaveSettlement.track(WIPED) { "saved" } }.exceptionOrNull()
            assertTrue(refused is CancellationException)
            assertEquals("saved", AttachmentSaveSettlement.track(OTHER) { "saved" })
            assertTrue("settling waits for the running Save", settlement.isActive)

            finish.complete(Unit)
            running.join()
            settlement.join()
            assertFalse(AttachmentSaveSettlement.isSettling(WIPED))
            assertEquals("saved", AttachmentSaveSettlement.track(WIPED) { "saved" })
        }

    private companion object {
        const val WIPED = "settlement-wiped"
        const val OTHER = "settlement-other"
        const val TIMEOUT_MS = 5_000L
    }
}
