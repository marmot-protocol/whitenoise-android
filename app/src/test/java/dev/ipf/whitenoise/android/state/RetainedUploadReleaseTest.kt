package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A retained send gives back the MDK staging of an upload no message admitted, exactly once, and never one MDK
 * admitted, whether by a separate admission or together with the upload (#4900).
 */
class RetainedUploadReleaseTest {
    /** Ciphertext hashes of each release, in order. */
    private val released = mutableListOf<List<String>>()

    /** Removing a send that never reached admission gives its upload back once, however often its sources end. */
    @Test
    fun anUnadmittedUploadIsGivenBackOnce() {
        val send = holding("unsent")
        send.releaseSource()
        send.releaseSource()
        assertEquals(listOf(listOf(hash("unsent"))), released)
    }

    /** A send removed while its upload ran gives back the upload as soon as it returns, since nothing will admit it. */
    @Test
    fun anUploadReturningAfterItsSendEndedIsGivenBackAtOnce() {
        val send = RetainedMediaUpload(listOf(PendingAttachment(byteArrayOf(1), "image/jpeg", "late.jpg")), null)
        send.releaseSource()
        assertTrue(released.isEmpty())
        send.holdUploadedReferences(listOf(reference("late")), ::record)
        assertEquals(listOf(listOf(hash("late"))), released)
    }

    /** A send MDK admitted, separately, with its upload or as a pending intent, keeps its upload when it leaves. */
    @Test
    fun anAdmittedUploadIsKept() {
        val separately = holding("separate").apply { markUploadAdmitted() }
        val withUpload = holding("combined").apply { localAcceptance = acceptance() }
        val pending = holding("pending").apply { acceptedPending = true }
        listOf(separately, withUpload, pending).forEach { it.releaseSource() }
        assertTrue(released.isEmpty())
    }

    /** A stale-epoch refusal gives back the refused upload at once; the Retry's new upload is released on its own. */
    @Test
    fun aStaleEpochRefusalGivesTheRefusedUploadBack() {
        val send = holding("stale")
        send.forgetUploadAfter(MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL))
        assertNull(send.uploadedReferences)
        assertEquals(listOf(listOf(hash("stale"))), released)
        send.holdUploadedReferences(listOf(reference("fresh")), ::record)
        send.releaseSource()
        assertEquals(listOf(listOf(hash("stale")), listOf(hash("fresh"))), released)
    }

    /** Any other failure keeps the upload for a publish-only Retry and gives nothing back yet. */
    @Test
    fun anotherFailureKeepsTheUploadForRetry() {
        val send = holding("kept")
        send.forgetUploadAfter(IllegalStateException("the relay is unavailable"))
        assertEquals(listOf(hash("kept")), send.uploadedReferences?.map { it.ciphertextSha256 })
        assertTrue(released.isEmpty())
    }

    /** A one-photo send whose upload returned the reference [name], released into [released]. */
    private fun holding(name: String) =
        RetainedMediaUpload(listOf(PendingAttachment(byteArrayOf(1), "image/jpeg", "$name.jpg")), caption = null)
            .apply { holdUploadedReferences(listOf(reference(name)), ::record) }

    /** Records one release by its ciphertext hashes. */
    private fun record(references: List<MediaAttachmentReferenceFfi>) {
        released += references.map(MediaAttachmentReferenceFfi::ciphertextSha256)
    }

    /** The uploaded reference named [name]. */
    private fun reference(name: String) = forwardTestReference(fileName = "$name.jpg", hashPrefix = name)

    /** The ciphertext hash of the reference named [name]. */
    private fun hash(name: String) = reference(name).ciphertextSha256

    /** MDK's acceptance of a send admitted together with its upload. */
    private fun acceptance(): SendSummaryFfi {
        val published = SendAcceptDispositionFfi.PUBLISHED
        return SendSummaryFfi(1u, listOf("message"), published, SendMaintenanceDispositionFfi.READY)
    }
}
