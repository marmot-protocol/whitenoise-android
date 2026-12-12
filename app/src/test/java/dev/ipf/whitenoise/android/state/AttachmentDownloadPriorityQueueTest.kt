package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority.Automatic
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority.Interactive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentDownloadPriorityQueueTest {
    @Test
    fun tappingLastOfTenAutomaticDownloadsAdmitsItNext() =
        runTimed {
            val gate = AttachmentDownloadGate(parallelism = 3)
            val release = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()
            val jobs = (0 until 10).map { i -> enqueue(gate, "file-$i", Automatic, started, release = release) }
            assertEquals(listOf("file-0", "file-1", "file-2"), started)
            assertTrue(gate.promote("file-9"))
            assertTrue(gate.promote("file-0"))
            release.complete(Unit)
            jobs.awaitAll()
            assertEquals("file-9", started[3])
        }

    @Test
    fun lanesAreFifoDuplicatePromotionIsIdempotentAndAutomaticWorkCannotStarve() =
        runTimed {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val firstRelease = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()
            val first = enqueue(gate, "active", Automatic, started, release = firstRelease)
            val automatic = enqueue(gate, "automatic", Automatic, started)
            val interactive = (0 until 4).map { i -> enqueue(gate, "tap-$i", Interactive, started) }
            assertTrue(gate.promote("tap-0"))
            assertTrue(gate.promote("tap-0"))
            firstRelease.complete(Unit)
            (listOf(first, automatic) + interactive).awaitAll()
            assertEquals(listOf("active", "tap-0", "tap-1", "tap-2", "automatic", "tap-3"), started)
        }

    @Test
    fun stoppingAutomaticQueueLeavesPromotedAndActiveWorkAlone() =
        runTimed {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val release = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()
            val active = enqueue(gate, "active", Automatic, started, release = release)
            val cancelled = enqueue(gate, "cancelled", Automatic, started)
            val promoted = enqueue(gate, "promoted", Automatic, started)
            val otherAccount = enqueue(gate, "other-account", Automatic, started, account = "account-b")
            gate.promote("promoted")
            assertEquals(1, gate.cancelQueuedAutomatic(ACCOUNT))
            release.complete(Unit)
            active.await()
            promoted.await()
            otherAccount.await()
            val cancellation = runCatching { cancelled.await() }.exceptionOrNull()
            assertTrue(cancelled.isCancelled)
            assertTrue(cancellation is AutomaticBacklogStoppedException)
            assertFalse("cancelled" in started)
            assertEquals(listOf("active", "promoted", "other-account"), started)
        }

    @Test
    fun replacementForAStaleDuplicateKeyWaitsWithoutBlockingOtherKeys() =
        runTimed {
            val gate = AttachmentDownloadGate(parallelism = 2)
            val releaseFirst = CompletableDeferred<Unit>()
            val releaseOther = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()
            val first = enqueue(gate, "same-key", Automatic, started, label = "first", release = releaseFirst)
            val replacement = enqueue(gate, "same-key", Interactive, started, label = "replacement")
            val other = enqueue(gate, "other-key", Automatic, started, label = "other", release = releaseOther)
            assertEquals(listOf("first", "other"), started)
            assertFalse(replacement.isCompleted)
            first.cancel()
            first.join()
            replacement.await()
            assertEquals(listOf("first", "other", "replacement"), started)
            releaseOther.complete(Unit)
            other.await()
        }

    @Test
    fun promotionBeforeAutomaticGateRegistrationIsStickyAndDoesNotDuplicateTheTransfer() =
        runTimed {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val releaseActive = CompletableDeferred<Unit>()
            val published = CompletableDeferred<Unit>()
            val allowRegistration = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()
            var promotedExecutions = 0
            val active = enqueue(gate, "active", Automatic, started, release = releaseActive)
            val promoted =
                async(start = CoroutineStart.UNDISPATCHED) {
                    published.complete(Unit)
                    allowRegistration.await()
                    gate.withPermit("late-tap", ACCOUNT, Automatic) {
                        promotedExecutions++
                        started += "late-tap"
                    }
                }
            published.await()
            assertTrue(gate.promote("late-tap"))
            val earlierAutomatic = enqueue(gate, "automatic", Automatic, started)
            allowRegistration.complete(Unit)
            releaseActive.complete(Unit)
            listOf(active, promoted, earlierAutomatic).awaitAll()
            assertEquals(listOf("active", "late-tap", "automatic"), started)
            assertEquals(1, promotedExecutions)
        }

    @Test
    fun interactiveOnlyAdmissionsDoNotCreateBurstDebtAgainstALaterTap() =
        runTimed {
            val gate = AttachmentDownloadGate(parallelism = 1)
            repeat(AttachmentDownloadGate.MAX_INTERACTIVE_BURST) { index ->
                gate.withPermit("warm-tap-$index", ACCOUNT, Interactive) {}
            }
            val releaseHolder = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()
            val holder = enqueue(gate, "holder", Interactive, started, release = releaseHolder)
            val automatic = enqueue(gate, "automatic", Automatic, started)
            val tapped = enqueue(gate, "tap", Interactive, started)
            releaseHolder.complete(Unit)
            listOf(holder, tapped, automatic).awaitAll()
            assertEquals(listOf("holder", "tap", "automatic"), started)
        }

    private fun runTimed(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TEST_TIMEOUT, block) }

    private fun CoroutineScope.enqueue(
        gate: AttachmentDownloadGate,
        key: String,
        priority: AttachmentDownloadPriority,
        started: MutableList<String>,
        account: String = ACCOUNT,
        label: String = key,
        release: CompletableDeferred<Unit>? = null,
    ): Deferred<Unit> =
        async(start = CoroutineStart.UNDISPATCHED) {
            gate.withPermit(key, account, priority) {
                started += label
                release?.await()
            }
        }

    private companion object {
        const val ACCOUNT = "account-a"
        const val TEST_TIMEOUT = 5_000L
    }
}
