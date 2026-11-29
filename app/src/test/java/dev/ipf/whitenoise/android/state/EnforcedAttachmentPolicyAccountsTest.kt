package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each account's native attachment policy is read once per runtime, not on every account refresh. */
class EnforcedAttachmentPolicyAccountsTest {
    private val runtime = Any()
    private val policies = mutableMapOf<String, AttachmentDownloadPolicyFfi>()
    private val reads = mutableListOf<String>()

    private suspend fun EnforcedAttachmentPolicyAccounts.enforce(
        owner: Any,
        accountRefs: List<String>,
        write: (String, AttachmentDownloadPolicyFfi) -> Unit = { ref, policy -> policies[ref] = policy },
    ) = enforceAppOwnedAttachmentAcquisitionPolicy(
        accountRefs = pending(owner, accountRefs),
        readPolicy = { ref ->
            reads += ref
            policies.getOrPut(ref) { AttachmentDownloadPolicyFfi(false, 2_000uL, 300uL, 40uL) }
        },
        writePolicy = { ref, policy -> write(ref, policy) },
        onEnforced = { ref -> confirm(owner, ref) },
    )

    @Test
    fun confirmedAccountsAreNotReadAgainBySameRuntime() =
        runTest {
            val enforced = EnforcedAttachmentPolicyAccounts()

            enforced.enforce(runtime, listOf("a", "b"))
            enforced.enforce(runtime, listOf("a", "b", "c"))

            assertEquals(listOf("a", "b", "c"), reads)
            assertTrue(policies.values.all { it.automatic })
        }

    @Test
    fun accountMissingFromAListIsReadAgainWhenItReturns() =
        runTest {
            val enforced = EnforcedAttachmentPolicyAccounts()

            enforced.enforce(runtime, listOf("a", "b"))
            enforced.enforce(runtime, listOf("a"))
            policies.remove("b")
            enforced.enforce(runtime, listOf("a", "b"))

            assertEquals(listOf("a", "b", "b"), reads)
            assertEquals(true, policies.getValue("b").automatic)
        }

    @Test
    fun newRuntimeReadsEveryAccountAgain() =
        runTest {
            val enforced = EnforcedAttachmentPolicyAccounts()

            enforced.enforce(runtime, listOf("a"))
            enforced.enforce(Any(), listOf("a"))

            assertEquals(listOf("a", "a"), reads)
        }

    @Test
    fun failedWriteIsNotConfirmed() =
        runTest {
            val enforced = EnforcedAttachmentPolicyAccounts()

            runCatching { enforced.enforce(runtime, listOf("a")) { _, _ -> error("write failed") } }
            enforced.enforce(runtime, listOf("a"))

            assertEquals(listOf("a", "a"), reads)
            assertEquals(true, policies.getValue("a").automatic)
        }
}
