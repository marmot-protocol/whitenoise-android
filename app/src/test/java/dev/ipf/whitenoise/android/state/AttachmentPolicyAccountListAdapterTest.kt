package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Drives the attachment-policy cache through the `MarmotInterface` adapters that startup and account refresh call,
 * so bypassing the cache in production fails here rather than only in a locally replayed orchestration.
 *
 * Startup and account refresh reach [EnforcedAttachmentPolicyAccounts] through [listAccountsWithAppAttachmentPolicy]
 * and [enforceAppOwnedAttachmentAcquisitionForKnownAccounts]. Identity creation bypasses it: the caller that adopts a
 * new identity (sign-up qualification, identity import, review demo) reads and enforces that one label through the
 * uncached [MarmotInterface.enforceAppOwnedAttachmentAcquisitionPolicy], because a new identity may reuse the label of
 * a removed account that this runtime still holds as confirmed. That enforcement does not depend on the cache and does
 * not update it. The next policy-aware complete account list reads and confirms the label only if it is still pending;
 * a label confirmed earlier in this runtime, and not yet missing from such a list, stays confirmed and is skipped.
 */
class AttachmentPolicyAccountListAdapterTest {
    private class NativeAccounts(
        vararg labels: String,
    ) {
        val accounts = labels.map { AccountSummaryFfi(it, it.padEnd(64, '0'), true, false, false, true, false) }
        val policies = labels.associateWith { AttachmentDownloadPolicyFfi(false, 2_000uL, 300uL, 40uL) }.toMutableMap()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val failWrites = mutableSetOf<String>()

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "listAccounts" -> accounts
                    "attachmentDownloadPolicy" -> {
                        val ref = args[0] as String
                        reads += ref
                        policies.getValue(ref)
                    }
                    "setAttachmentDownloadPolicy" -> {
                        val ref = args[0] as String
                        writes += ref
                        check(failWrites.remove(ref).not()) { "native write failed for $ref" }
                        policies[ref] = args[1] as AttachmentDownloadPolicyFfi
                        Unit
                    }
                    else -> error("unexpected native call ${method.name}")
                }
            } as MarmotInterface
    }

    @Test
    fun startupAndRefreshReadEachEnforcedAccountOncePerRuntime() =
        runTest {
            val native = NativeAccounts("alice", "bob")

            native.marmot.enforceAppOwnedAttachmentAcquisitionForKnownAccounts()
            val refreshed = native.marmot.listAccountsWithAppAttachmentPolicy()
            native.marmot.listAccountsWithAppAttachmentPolicy()

            assertEquals(native.accounts, refreshed)
            assertEquals(listOf("alice", "bob"), native.reads)
            assertEquals(listOf("alice", "bob"), native.writes)
            assertTrue(native.policies.values.all { it.automatic })
        }

    @Test
    fun failedWriteIsRetriedOnTheNextCompleteAccountList() =
        runTest {
            val native = NativeAccounts("alice", "bob")
            native.failWrites += "bob"

            val startup = runCatching { native.marmot.enforceAppOwnedAttachmentAcquisitionForKnownAccounts() }
            assertTrue(startup.isFailure)
            assertFalse(native.policies.getValue("bob").automatic)

            native.marmot.listAccountsWithAppAttachmentPolicy()
            // The first complete list after the failure retries only the failed account and enables it.
            assertEquals(listOf("alice", "bob", "bob"), native.reads)
            assertEquals(listOf("alice", "bob", "bob"), native.writes)
            assertTrue(native.policies.values.all { it.automatic })

            native.marmot.listAccountsWithAppAttachmentPolicy()
            assertEquals(listOf("alice", "bob", "bob"), native.reads)
            assertEquals(listOf("alice", "bob", "bob"), native.writes)
        }

    @Test
    fun aNewRuntimeReadsEveryAccountAgain() =
        runTest {
            val first = NativeAccounts("alice")
            val second = NativeAccounts("alice")

            first.marmot.listAccountsWithAppAttachmentPolicy()
            second.marmot.listAccountsWithAppAttachmentPolicy()
            second.marmot.listAccountsWithAppAttachmentPolicy()

            assertEquals(listOf("alice"), first.reads)
            assertEquals(listOf("alice"), second.reads)
        }
}
