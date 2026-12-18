package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The per-chat upload locks leave [EmojiUploadCache] with their last user and never break mutual exclusion. */
class EmojiUploadCacheLockTest {
    private val engine = nativeBoundary { method, _ -> error("unexpected native call: $method") }

    /** A chat's lock stays while one caller holds it and another waits, and goes once both are done. */
    @Test
    fun aLockIsDroppedOnlyAfterItsLastWaiterFinishes() =
        runTest {
            val cache = EmojiUploadCache()
            val release = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            val first =
                async {
                    cache.referencesFor(engine, "a", "g", emptyList(), {
                        order += "first"
                        release.await()
                        1uL
                    })
                }
            runCurrent()
            val second =
                async {
                    cache.referencesFor(engine, "a", "g", emptyList(), {
                        order += "second"
                        1uL
                    })
                }
            val other =
                async {
                    cache.referencesFor(engine, "a", "other", emptyList(), {
                        order += "other"
                        1uL
                    })
                }
            runCurrent()

            assertEquals("the waiter ran inside the holder", listOf("first", "other"), order)
            assertEquals(1, cache.lockCount)

            release.complete(Unit)
            first.await()
            second.await()
            other.await()
            assertEquals(listOf("first", "other", "second"), order)
            assertEquals(0, cache.lockCount)
        }

    /** A failed or cancelled caller still releases its share of the lock. */
    @Test
    fun aCancelledCallerLeavesNoLockBehind() =
        runTest {
            val cache = EmojiUploadCache()
            val held = CompletableDeferred<Unit>()
            val caller =
                async {
                    cache.referencesFor(engine, "a", "g", emptyList(), {
                        held.await()
                        1uL
                    })
                }
            runCurrent()
            assertEquals(1, cache.lockCount)

            caller.cancel()
            runCurrent()

            assertEquals(0, cache.lockCount)
        }
}
