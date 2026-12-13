package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the retire, ownership and serialization contract of [RetirableAccountOwner] independently of its subclasses. */
class RetirableAccountOwnerTest {
    /** Minimal owner that counts refreshes and exposes the protected helpers. */
    private class TestOwner(
        owns: () -> Boolean = { true },
    ) : RetirableAccountOwner<String, String>("account", owns) {
        var refreshes = 0

        /** Counts a refresh. */
        override suspend fun refresh() {
            refreshes++
        }

        /** Labels the failure with the action and message. */
        override fun mapFailure(
            action: String,
            error: Throwable,
        ): String = "$action:${error.message}"

        /** Exposes [act]. */
        suspend fun perform(
            action: String,
            run: suspend () -> Unit,
        ) = act(action, run)

        /** Exposes [runExclusive]. */
        suspend fun exclusive(
            action: String,
            block: suspend () -> Unit,
        ) = runExclusive(action, block)

        /** Exposes [read]. */
        suspend fun <T> readValue(call: suspend () -> T): T? = read(call)
    }

    /** A failed action is mapped once, cleared by [RetirableAccountOwner.failureShown], and followed by a refresh. */
    @Test
    fun failedActionIsRecordedThenRefreshedAndCleared() =
        runBlocking {
            val owner = TestOwner()

            owner.perform("send") { error("boom") }

            assertEquals("send:boom", owner.failure)
            assertNull(owner.running)
            assertEquals(1, owner.refreshes)
            owner.failureShown()
            assertNull(owner.failure)
        }

    /** After retire, actions are dropped without running, failing or refreshing. */
    @Test
    fun retiredOwnerDropsActions() =
        runBlocking {
            val owner = TestOwner()
            owner.retire()
            var ran = false

            owner.perform("send") { ran = true }

            assertFalse(ran)
            assertNull(owner.failure)
            assertEquals(0, owner.refreshes)
        }

    /** A failure that lands after ownership moved on is not published. */
    @Test
    fun lateFailureAfterOwnershipLossIsDropped() =
        runBlocking {
            var live = true
            val owner = TestOwner { live }

            owner.perform("send") {
                live = false
                error("late")
            }

            assertNull(owner.failure)
        }

    /** An overlapping action is dropped rather than queued, while the running action is reported. */
    @Test
    fun overlappingActionIsDroppedWhileFirstRuns() =
        runBlocking {
            val owner = TestOwner()
            val gate = CompletableDeferred<Unit>()
            val first = async { owner.exclusive("first") { gate.await() } }
            yield()

            assertEquals("first", owner.running)
            assertFalse(owner.exclusive("second") { error("must not run") })

            gate.complete(Unit)
            assertTrue(first.await())
            assertNull(owner.running)
        }

    /** A failing read keeps the prior value by returning null instead of throwing. */
    @Test
    fun failingReadReturnsNull() =
        runBlocking {
            val owner = TestOwner()

            assertNull(owner.readValue<Int> { error("read failed") })
            assertEquals(7, owner.readValue { 7 })
        }
}
