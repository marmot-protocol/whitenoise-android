package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentPolicyStartupOrderingTest {
    /** Enabling host-managed demand preserves every native numeric storage limit. */
    @Test
    fun containmentChangesOnlyAutomatic() =
        runTest {
            val original =
                AttachmentDownloadPolicyFfi(
                    automatic = false,
                    retainedBytes = 2_000uL,
                    diskReserve = 300uL,
                    transferLimit = 40uL,
                )
            val writes = mutableListOf<Pair<String, AttachmentDownloadPolicyFfi>>()

            enforceAppOwnedAttachmentAcquisitionPolicy(
                accountRefs = listOf("personal", "personal"),
                readPolicy = { original },
                writePolicy = { accountRef, policy -> writes += accountRef to policy },
            )

            assertEquals(listOf("personal" to original.copy(automatic = true)), writes)
        }

    /** An already-enabled account is not rewritten during startup or refresh. */
    @Test
    fun enabledPolicyDoesNotCauseAWrite() =
        runTest {
            var writes = 0

            enforceAppOwnedAttachmentAcquisitionPolicy(
                accountRefs = listOf("personal"),
                readPolicy = {
                    AttachmentDownloadPolicyFfi(
                        automatic = true,
                        retainedBytes = 2_000uL,
                        diskReserve = 300uL,
                        transferLimit = 40uL,
                    )
                },
                writePolicy = { _, _ -> writes += 1 },
            )

            assertEquals(0, writes)
        }

    /** A failed policy write aborts containment instead of publishing a partially safe account set. */
    @Test
    fun policyFailureStopsBeforeLaterAccounts() =
        runTest {
            val reads = mutableListOf<String>()
            val failure = IllegalStateException("fixture policy write failed")

            val thrown =
                runCatching {
                    enforceAppOwnedAttachmentAcquisitionPolicy(
                        accountRefs = listOf("personal", "work"),
                        readPolicy = { accountRef ->
                            reads += accountRef
                            AttachmentDownloadPolicyFfi(false, 2_000uL, 300uL, 40uL)
                        },
                        writePolicy = { _, _ -> throw failure },
                    )
                }.exceptionOrNull()

            assertTrue(thrown === failure)
            assertEquals(listOf("personal"), reads)
        }
}
