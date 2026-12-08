package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only an explicit promotion escalates an acquisition's owner; passive durable work keeps its pause grace (#4901). */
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
}
