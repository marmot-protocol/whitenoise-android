package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImpersonationPictureTest {
    private val known = "11".repeat(32)
    private val stranger = "22".repeat(32)
    private val second = "33".repeat(32)
    private val picture = ProfilePictureFingerprint(0xBDBDBD, 0xAEAEAE, 0x1B1B1B, 0x2E2E2E)
    private val candidate = LookalikeCandidate(stranger, emptyList(), pictureFingerprint = picture)
    private val reference =
        TrustedContactReference(
            known,
            listOf("Alice"),
            priority = ImpersonationDetector.PRIORITY_FOLLOW,
            pictureFingerprint = picture,
        )

    /** Keep the caution bound to an unknown candidate, the trusted peer and their dismissal pair. */
    @Test
    fun aSharedPictureWithADistinctKeyIsOnlyADismissibleCaution() {
        val match = ImpersonationDetector.detect(candidate, listOf(reference), setOf(known))
        assertEquals(
            LookalikeMatch(known, "Alice", LookalikeSeverity.Caution, LookalikeReason.ProfilePictureLookalike),
            match,
        )
        assertNull(ImpersonationDetector.detect(candidate, listOf(reference), setOf(known, stranger)))
        assertNull(ImpersonationDetector.detect(candidate.copy(accountIdHex = known), listOf(reference), emptySet()))
        assertNull(ImpersonationDetector.detect(candidate, listOf(reference), setOf(known), setOf(stranger to known)))
    }

    /** Do not attribute a shared picture to an arbitrary contact or override a textual match. */
    @Test
    fun sharedPicturesAcrossMultipleContactsAreAmbiguousAndTextEvidenceWins() {
        val shared = reference.copy(accountIdHex = second, labels = listOf("Riley"))
        assertNull(ImpersonationDetector.detect(candidate, listOf(reference, shared), setOf(known, second)))

        val textReference = shared.copy(pictureFingerprint = null)
        val textualCandidate = candidate.copy(labels = listOf("Riley"))
        val match =
            ImpersonationDetector.detect(textualCandidate, listOf(reference, textReference), setOf(known, second))
        assertEquals(second, match?.matchedAccountIdHex)
        assertEquals(LookalikeReason.ExactSkeleton, match?.reason)
    }
}
