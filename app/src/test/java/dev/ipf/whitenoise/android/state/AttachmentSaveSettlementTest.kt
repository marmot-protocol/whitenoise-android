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
import java.util.concurrent.atomic.AtomicBoolean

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
            try {
                started.await()
                val settlement = launch(Dispatchers.Default) { AttachmentSaveSettlement.holding(WIPED) {} }
                withTimeout(TIMEOUT_MS) { while (!AttachmentSaveSettlement.isSettling(WIPED)) yield() }
                assertRefused()
                assertEquals("saved", AttachmentSaveSettlement.track(OTHER) { "saved" })
                assertTrue("settling waits for the running Save", settlement.isActive)
                finish.complete(Unit)
                running.join()
                settlement.join()
            } finally {
                finish.complete(Unit)
            }
            assertFalse(AttachmentSaveSettlement.isSettling(WIPED))
            assertEquals("saved", AttachmentSaveSettlement.track(WIPED) { "saved" })
        }

    /** A Save still fetching its file must not make the settlement wait, and must not write when the fetch returns. */
    @Test
    fun aSaveStillFetchingIsStoppedWithoutWaitingForItsFetch() =
        runBlocking {
            val fetching = CompletableDeferred<Unit>()
            val fetched = CompletableDeferred<Unit>()
            val wrote = AtomicBoolean()
            val save =
                launch(Dispatchers.Default) {
                    runCatching {
                        AttachmentSaveSettlement.track(WIPED) {
                            AttachmentSaveSettlement.fetching {
                                fetching.complete(Unit)
                                withContext(NonCancellable) { fetched.await() }
                            }
                            wrote.set(true)
                        }
                    }
                }
            try {
                fetching.await()
                withTimeout(TIMEOUT_MS) { AttachmentSaveSettlement.holding(WIPED) {} }
                assertTrue("the fetch goes on without the settlement", save.isActive)
            } finally {
                fetched.complete(Unit)
            }
            save.join()
            assertFalse("a settled Save must not write once its fetch returns", wrote.get())
        }

    @Test
    fun aHeldAccountRefusesSavesUntilItsBlockReturns() =
        runBlocking {
            val result =
                AttachmentSaveSettlement.holding(WIPED) {
                    assertRefused()
                    assertEquals("saved", AttachmentSaveSettlement.track(OTHER) { "saved" })
                    "wiped"
                }
            assertEquals("wiped", result)
            assertFalse(AttachmentSaveSettlement.isSettling(WIPED))
            assertEquals("saved", AttachmentSaveSettlement.track(WIPED) { "saved" })
        }

    private suspend fun assertRefused() {
        val refused = runCatching { AttachmentSaveSettlement.track(WIPED) { "saved" } }.exceptionOrNull()
        assertTrue(refused is CancellationException)
    }

    private companion object {
        const val WIPED = "settlement-wiped"
        const val OTHER = "settlement-other"
        const val TIMEOUT_MS = 5_000L
    }
}
