package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Blocked reads must outlive the caller's bounded await without multiplying native work. */
class NotificationCandidateReadCoordinatorTest {
    /** A healthy in-flight enrichment delays a different message briefly instead of rejecting its first post. */
    @Test
    fun aDifferentCandidateWaitsForTheSameConversation() =
        runTest {
            val coordinator = newCoordinator()
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val key = NotificationCandidateReadKey("account", "chat", "first", 1, 1)
            val first =
                async {
                    coordinator.read(key, 2_000) {
                        calls++
                        release.await()
                        NotificationCandidateState.Unread
                    }
                }
            runCurrent()
            assertEquals(1, calls)
            val second =
                async {
                    coordinator.read(key.copy(messageIdHex = "second"), 2_000) {
                        calls++
                        NotificationCandidateState.Read
                    }
                }
            advanceTimeBy(200)
            runCurrent()
            assertFalse("busy admission waits rather than returning Unknown", second.isCompleted)
            release.complete(Unit)
            assertEquals(NotificationCandidateState.Unread, first.await())
            assertEquals(NotificationCandidateState.Read, second.await())
            assertEquals(2, calls)
        }

    /** Global saturation wakes when any slot retires, even if the oldest binding remains blocked. */
    @Test
    fun aFifthConversationWaitsForAnyAvailableSlot() =
        runTest {
            val coordinator = newCoordinator()
            val releases = List(4) { CompletableDeferred<Unit>() }
            var entered = 0
            val running =
                releases.mapIndexed { index, release ->
                    async {
                        val key = NotificationCandidateReadKey("account", "chat$index", "message", 1, 1)
                        coordinator.read(key, 2_000) {
                            entered++
                            release.await()
                            NotificationCandidateState.Unread
                        }
                    }
                }
            runCurrent()
            assertEquals(4, entered)
            val fifth =
                async {
                    val key = NotificationCandidateReadKey("account", "fifth", "message", 1, 1)
                    coordinator.read(key, 2_000) { NotificationCandidateState.Read }
                }
            runCurrent()
            assertFalse("a healthy full gate must wait for admission", fifth.isCompleted)
            releases[2].complete(Unit)
            assertEquals(NotificationCandidateState.Read, fifth.await())
            assertFalse("the oldest binding is still held", running.first().isCompleted)
            releases.forEach { it.complete(Unit) }
            running.forEach { assertEquals(NotificationCandidateState.Unread, it.await()) }
        }

    /** A later phase must observe current state rather than reuse a completed first-post decision. */
    @Test
    fun aCompletedCandidateIsReadAgain() =
        runTest {
            val coordinator = newCoordinator()
            var calls = 0
            val key = NotificationCandidateReadKey("account", "chat", "message", 1, 1)
            assertEquals(
                NotificationCandidateState.Unread,
                coordinator.read(key, 1_000) {
                    calls++
                    NotificationCandidateState.Unread
                },
            )
            assertEquals(
                NotificationCandidateState.Read,
                coordinator.read(key, 1_000) {
                    calls++
                    NotificationCandidateState.Read
                },
            )
            assertEquals(2, calls)
        }

    /** A timed-out retry joins the same binding, while another conversation has independent admission. */
    @Test
    fun aBlockedReadIsBoundedAndDoesNotOccupyAnotherConversation() =
        runTest {
            val coordinator = newCoordinator()
            val release = CompletableDeferred<Unit>()
            var calls = 0
            var finished = false
            val key = NotificationCandidateReadKey("account", "chat", "message", 1, 1)
            val read: suspend () -> NotificationCandidateState = {
                calls++
                release.await()
                finished = true
                NotificationCandidateState.Unread
            }
            assertNull(coordinator.read(key, 100, read))
            assertNull(coordinator.read(key, 100, read))
            assertEquals("two awaits must not wait for the blocked binding", 200L, testScheduler.currentTime)
            assertEquals(1, calls)
            assertEquals(
                NotificationCandidateState.Unread,
                coordinator.read(key.copy(groupIdHex = "other"), 1_000) { NotificationCandidateState.Unread },
            )
            assertFalse("the first binding remains blocked", finished)
            assertNull(coordinator.read(key.copy(postEpoch = 2), 100) { error("must not join a previous epoch") })
        }

    /** Four genuinely blocked conversations saturate the bound instead of creating an unbounded native queue. */
    @Test
    fun abandonedCallsKeepAdmissionUntilActualCompletion() =
        runTest {
            val coordinator = newCoordinator()
            val release = CompletableDeferred<Unit>()
            var entered = 0
            repeat(4) { index ->
                val key = NotificationCandidateReadKey("account", "chat$index", "message", 1, 1)
                assertNull(
                    coordinator.read(key, 100) {
                        entered++
                        release.await()
                        NotificationCandidateState.Unread
                    },
                )
            }
            assertEquals(4, entered)
            val fifth =
                async(start = CoroutineStart.UNDISPATCHED) {
                    val key = NotificationCandidateReadKey("account", "fifth", "message", 1, 1)
                    coordinator.read(key, 2_000) { error("no fifth native read is admitted") }
                }
            assertTrue("abandoned saturation rejects without suspending for its deadline", fifth.isCompleted)
            assertNull(fifth.await())
        }

    /** A different candidate rejects synchronously after timeout; only actual completion frees its native slot. */
    @Test
    fun aDifferentCandidateRejectsAnAbandonedConversationWithoutWaiting() =
        runTest {
            val coordinator = newCoordinator()
            val release = CompletableDeferred<Unit>()
            var finished = false
            val key = NotificationCandidateReadKey("account", "chat", "first", 1, 1)
            assertNull(
                coordinator.read(key, 100) {
                    release.await()
                    finished = true
                    NotificationCandidateState.Unread
                },
            )
            val nextKey = key.copy(messageIdHex = "second")
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    coordinator.read(nextKey, 2_000) { error("an abandoned slot must remain occupied") }
                }
            assertTrue("rejection must complete before yielding to another budget", second.isCompleted)
            assertNull(second.await())
            assertFalse("the native binding is still held", finished)
            release.complete(Unit)
            runCurrent()
            assertTrue(finished)
            assertEquals(
                NotificationCandidateState.Read,
                coordinator.read(nextKey, 1_000) { NotificationCandidateState.Read },
            )
        }

    /** Abandoned holders must not turn a healthy fourth slot into global fail-fast suppression. */
    @Test
    fun mixedSaturationStillWaitsForTheHealthyHolder() =
        runTest {
            val coordinator = newCoordinator()
            val abandonedRelease = CompletableDeferred<Unit>()
            val healthyRelease = CompletableDeferred<Unit>()
            var abandonedFinished = 0
            var healthyEntered = false
            repeat(3) { index ->
                val key = NotificationCandidateReadKey("account", "abandoned$index", "message", 1, 1)
                assertNull(
                    coordinator.read(key, 100) {
                        abandonedRelease.await()
                        abandonedFinished++
                        NotificationCandidateState.Unread
                    },
                )
            }
            val healthy =
                async {
                    val key = NotificationCandidateReadKey("account", "healthy", "message", 1, 1)
                    coordinator.read(key, 2_000) {
                        healthyEntered = true
                        healthyRelease.await()
                        NotificationCandidateState.Unread
                    }
                }
            runCurrent()
            assertTrue(healthyEntered)
            val fifth =
                async {
                    val key = NotificationCandidateReadKey("account", "fifth", "message", 1, 1)
                    coordinator.read(key, 2_000) { NotificationCandidateState.Read }
                }
            runCurrent()
            assertFalse("a healthy holder can still retire within budget", fifth.isCompleted)
            healthyRelease.complete(Unit)
            assertEquals(NotificationCandidateState.Unread, healthy.await())
            assertEquals(NotificationCandidateState.Read, fifth.await())
            assertEquals("abandoned bindings are still held", 0, abandonedFinished)
        }

    /** A waiting fifth chat wakes when the last healthy holder expires, without renewing its own deadline. */
    @Test
    fun anAdmissionWaiterWakesWhenAllHoldersBecomeAbandoned() =
        runTest {
            val coordinator = newCoordinator()
            val release = CompletableDeferred<Unit>()
            var entered = 0
            val holders =
                List(4) { index ->
                    async {
                        val key = NotificationCandidateReadKey("account", "chat$index", "message", 1, 1)
                        coordinator.read(key, 1_000) {
                            entered++
                            release.await()
                            NotificationCandidateState.Unread
                        }
                    }
                }
            runCurrent()
            assertEquals(4, entered)
            val fifth =
                async {
                    val key = NotificationCandidateReadKey("account", "fifth", "message", 1, 1)
                    coordinator.read(key, 5_000) { error("all native slots remain occupied") }
                }
            runCurrent()
            assertFalse("initially healthy holders must permit waiting", fifth.isCompleted)
            holders.forEach { assertNull(it.await()) }
            assertNull(fifth.await())
            assertEquals("the waiter wakes at the holders' expiry, not its own", 1_000L, testScheduler.currentTime)
        }

    private fun TestScope.newCoordinator() =
        NotificationCandidateReadCoordinator(
            backgroundScope,
            StandardTestDispatcher(testScheduler),
        )
}
