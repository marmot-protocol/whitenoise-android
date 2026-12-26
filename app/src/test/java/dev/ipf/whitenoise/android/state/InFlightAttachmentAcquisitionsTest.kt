package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority.Automatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Only an explicit promotion escalates an acquisition's owner, so passive durable work keeps its pause grace, and a new
 * owner inherits nothing a tap asked of the owner it replaces (#4901).
 */
class InFlightAttachmentAcquisitionsTest {
    /**
     * An Interactive caller that joins an automatic owner moves it forward in the gate but does not escalate it: a
     * durable observer must not lose the pause grace that way. Only the explicit promotion a live tap makes escalates.
     */
    @Test
    fun aJoinPromotesWithoutEscalatingAndOnlyAnExplicitTapEscalates() =
        runTest {
            val acquisitions = InFlightAttachmentAcquisitions(backgroundScope, AttachmentDownloadGate(parallelism = 1))
            val release = CompletableDeferred<Unit>()
            val owner =
                acquisitions.acquire("file", AttachmentDownloadPriority.Automatic) {
                    release.await()
                    AttachmentAcquisitionOutcome.LegacyBytes(byteArrayOf(1))
                }

            acquisitions.acquire("file", AttachmentDownloadPriority.Interactive) { error("a join never runs") }
            assertFalse("a join does not escalate", acquisitions.isEscalated("file"))
            acquisitions.escalate("file") { true }
            assertTrue("an explicit tap escalates", acquisitions.isEscalated("file"))

            release.complete(Unit)
            owner.await()
            assertFalse("the escalation ends with its owner", acquisitions.isEscalated("file"))
        }

    /**
     * A tap a user Cancel superseded escalates nothing. Its refusal is checked under the registry's lock, the lock the
     * Cancel stops owners under, so the owner it meets stays automatic, whenever the tap arrives (#4901).
     */
    @Test
    fun aTapACancelSupersededEscalatesNothing() =
        runTest {
            val acquisitions = InFlightAttachmentAcquisitions(backgroundScope, AttachmentDownloadGate(parallelism = 1))
            val release = CompletableDeferred<Unit>()
            val owner =
                acquisitions.acquire("file", AttachmentDownloadPriority.Automatic) {
                    release.await()
                    AttachmentAcquisitionOutcome.LegacyBytes(byteArrayOf(1))
                }

            val refused = runCatching { acquisitions.escalate("file") { false } }.exceptionOrNull()

            assertTrue("$refused", refused is AttachmentTransferCancelledByUserException)
            assertFalse("the owner stays automatic", acquisitions.isEscalated("file"))
            release.complete(Unit)
            owner.await()
        }

    /**
     * A user Cancel drops the promotion a tap saved for an owner that had not reached the download queue yet. A
     * replacement that queues before the cancelled owner has finished stopping is then ordinary automatic work, and
     * waits behind automatic work that queued before it (#4901).
     */
    @Test
    fun aCancelledOwnersPromotionDoesNotPassToItsReplacement() =
        runTest {
            val admitted = orderAfterReplacing { acquisitions -> acquisitions.escalate("file") { true } }

            assertEquals("the replacement keeps its automatic place", listOf("earlier", "file"), admitted)
        }

    /**
     * A visible bubble's demand made of an owner that had not reached the download queue yet ends with that owner's
     * Cancel too, so its replacement does not queue ahead of background work that queued before it (#4901).
     */
    @Test
    fun aCancelledOwnersVisibleDemandDoesNotPassToItsReplacement() =
        runTest {
            val admitted =
                orderAfterReplacing { acquisitions ->
                    acquisitions.acquire("file", Automatic, foreground = true) { error("a join never runs") }
                }

            assertEquals("the replacement keeps its background place", listOf("earlier", "file"), admitted)
        }

    /** Ending a session keeps the owner a Save needs: its caller gets the result, and Cancel can still stop it. */
    @Test
    fun endingTheSessionKeepsOnlyTheNamedOwner() =
        runTest {
            val acquisitions = InFlightAttachmentAcquisitions(backgroundScope, AttachmentDownloadGate(parallelism = 2))
            val release = CompletableDeferred<Unit>()
            val (kept, ended) =
                listOf("kept", "ended").map { key ->
                    acquisitions.acquire(key, AttachmentDownloadPriority.Interactive) {
                        release.await()
                        AttachmentAcquisitionOutcome.LegacyBytes(byteArrayOf(1))
                    }
                }

            acquisitions.cancelAll(keep = { it == "kept" })

            assertTrue("other fetches stop", ended.isCancelled)
            assertFalse(acquisitions.isActive("ended"))
            assertTrue("the kept fetch still answers a Cancel", acquisitions.isActive("kept"))
            release.complete(Unit)
            kept.await()
            assertFalse("a finished fetch is forgotten", acquisitions.isActive("kept"))
        }

    /**
     * With the only slot busy and an earlier background download queued, asks [ask] of an automatic owner of `file`
     * that has not reached the queue, cancels it while it keeps stopping, and queues a replacement before it has
     * stopped. Returns the order the earlier download and the replacement were admitted in.
     */
    private suspend fun TestScope.orderAfterReplacing(ask: (InFlightAttachmentAcquisitions) -> Unit): List<String> {
        val gate = AttachmentDownloadGate(parallelism = 1)
        val acquisitions = InFlightAttachmentAcquisitions(backgroundScope, gate)
        val admitted = mutableListOf<String>()
        val busy = CompletableDeferred<Unit>()
        backgroundScope.launch { gate.withPermit("busy", "alice", Automatic) { busy.await() } }
        backgroundScope.launch { gate.withPermit("earlier", "alice", Automatic) { admitted += "earlier" } }
        val stopping = CompletableDeferred<Unit>()
        acquisitions.acquire("file", Automatic) {
            withContext(NonCancellable) { stopping.await() }
            AttachmentAcquisitionOutcome.LegacyBytes(byteArrayOf(1))
        }
        runCurrent()

        ask(acquisitions)
        acquisitions.cancel("file", AttachmentTransferCancelledByUserException())
        val replacement =
            acquisitions.acquire("file", Automatic) {
                gate.withPermit("file", "alice", Automatic) { admitted += "file" }
                AttachmentAcquisitionOutcome.LegacyBytes(byteArrayOf(2))
            }
        runCurrent()
        busy.complete(Unit)
        replacement.await()
        stopping.complete(Unit)
        return admitted
    }
}
