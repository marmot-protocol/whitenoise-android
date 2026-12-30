package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the retire, ownership and serialization contract of [RetirableAccountOwner] independently of its subclasses. */
@OptIn(ExperimentalCoroutinesApi::class)
class RetirableAccountOwnerTest {
    /** Minimal owner that counts refreshes and exposes the protected helpers. */
    private class TestOwner(
        actionScope: CoroutineScope? = null,
        val unseen: MutableList<String> = mutableListOf(),
        owns: () -> Boolean = { true },
    ) : RetirableAccountOwner<String, String>("account", owns, actionScope, { unseen += it }) {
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

    /** Cancelling the caller and retiring the owner leaves the action running; its failure is handed on once. */
    @Test
    fun anActionOutlivesItsCallerAndHandsOnItsFailure() =
        runTest {
            val owner = TestOwner(actionScope = backgroundScope)
            val gate = CompletableDeferred<Unit>()
            val caller =
                launch {
                    owner.perform("send") {
                        gate.await()
                        error("refused")
                    }
                }
            runCurrent()

            caller.cancel()
            owner.retire()
            runCurrent()
            assertTrue(owner.unfinished)

            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf("send:refused"), owner.unseen)
            assertNull(owner.failure)
            assertEquals(0, owner.refreshes)
            assertFalse(owner.unfinished)
        }

    /** A screen reopened during an action blocks a second one and gets the failure itself, then a refresh. */
    @Test
    fun aResumedOwnerShowsTheFailureItself() =
        runTest {
            val owner = TestOwner(actionScope = backgroundScope)
            val gate = CompletableDeferred<Unit>()
            val caller =
                launch {
                    owner.perform("send") {
                        gate.await()
                        error("refused")
                    }
                }
            runCurrent()
            caller.cancel()
            owner.retire()

            owner.resume()
            owner.perform("again") { error("must not run") }
            gate.complete(Unit)
            runCurrent()

            assertEquals("send:refused", owner.failure)
            assertTrue(owner.unseen.isEmpty())
            assertEquals(1, owner.refreshes)
        }

    /** A failure recorded just before the screen goes is handed on once, unless the screen already shows it. */
    @Test
    fun retiringHandsOnOnlyAnUnshownFailure() =
        runBlocking {
            val unshown = TestOwner()
            unshown.perform("send") { error("boom") }
            unshown.retire()
            unshown.retire()
            assertEquals(listOf("send:boom"), unshown.unseen)
            assertNull(unshown.failure)

            val showing = TestOwner()
            showing.perform("send") { error("boom") }
            showing.failureOnScreen = true
            showing.retire()
            assertTrue(showing.unseen.isEmpty())

            val shown = TestOwner()
            shown.perform("send") { error("boom") }
            shown.failureShown()
            shown.retire()
            assertTrue(shown.unseen.isEmpty())
        }

    /** After an ownership change a retired owner is no longer unfinished and its late failure is dropped. */
    @Test
    fun aRetiredOwnersFailureIsDroppedAfterOwnershipLoss() =
        runTest {
            var live = true
            val owner = TestOwner(actionScope = backgroundScope) { live }
            val gate = CompletableDeferred<Unit>()
            launch {
                owner.perform("send") {
                    gate.await()
                    error("late")
                }
            }
            runCurrent()
            owner.retire()
            live = false
            assertFalse(owner.unfinished)

            gate.complete(Unit)
            runCurrent()
            assertTrue(owner.unseen.isEmpty())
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
