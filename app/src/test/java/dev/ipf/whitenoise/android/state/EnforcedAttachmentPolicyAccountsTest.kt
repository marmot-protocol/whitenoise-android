package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Each account's native attachment policy is read once per runtime, not on every account refresh. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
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

    /** Verifies persisted markers skip repeat cold starts, skip signed-out accounts, and enforce on restore. */
    @Test
    fun persistedMarkersSkipRepeatColdStartsSkipSignedOutAndEnforceOnRestore() =
        runTest {
            val prefs =
                RuntimeEnvironment
                    .getApplication()
                    .getSharedPreferences("enforced_policy_test", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val signedInA = summary("acct-a", "aa".repeat(32), signedOut = false)
            val signedInB = summary("acct-b", "bb".repeat(32), signedOut = false)
            val signedOutC = summary("acct-c", "cc".repeat(32), signedOut = true)
            val bootReads = mutableListOf<String>()
            val firstRuntime = Any()
            val tracker1 = EnforcedAttachmentPolicyAccounts { prefs }
            enforceForAccounts(tracker1, firstRuntime, listOf(signedInA, signedInB, signedOutC), bootReads)
            assertEquals(listOf("acct-a", "acct-b"), bootReads)

            // Cold start 2 (new runtime + new tracker): zero reads for already-enforced accounts.
            val secondRuntime = Any()
            val tracker2 = EnforcedAttachmentPolicyAccounts { prefs }
            enforceForAccounts(tracker2, secondRuntime, listOf(signedInA, signedInB, signedOutC), bootReads)
            assertEquals(listOf("acct-a", "acct-b"), bootReads)

            // Restoring signed-out account C triggers exactly one enforcement read before activation.
            val restoredC = signedOutC.copy(signedOut = false, running = true)
            enforceForAccounts(tracker2, secondRuntime, listOf(signedInA, signedInB, restoredC), bootReads)
            assertEquals(listOf("acct-a", "acct-b", "acct-c"), bootReads)

            // Signing out previously confirmed account A evicts its in-memory and persisted marker,
            // so a cold start while signed out performs 0 reads and restoring A later re-verifies natively.
            val signedOutA = signedInA.copy(signedOut = true, running = false)
            enforceForAccounts(tracker2, secondRuntime, listOf(signedOutA, signedInB, restoredC), bootReads)
            assertFalse(prefs.contains(attachmentPolicyEnforcedKey("acct-a")))
            val thirdRuntime = Any()
            val tracker3 = EnforcedAttachmentPolicyAccounts { prefs }
            enforceForAccounts(tracker3, thirdRuntime, listOf(signedOutA, signedInB, restoredC), bootReads)
            assertEquals(listOf("acct-a", "acct-b", "acct-c"), bootReads)
            enforceForAccounts(tracker3, thirdRuntime, listOf(signedInA, signedInB, restoredC), bootReads)
            assertEquals(listOf("acct-a", "acct-b", "acct-c", "acct-a"), bootReads)
        }

    /** Verifies in-runtime identity replacement under the same label still re-enforces natively. */
    @Test
    fun sameRuntimeIdentityChangeUnderSameLabelForcesRecheck() =
        runTest {
            val prefs =
                RuntimeEnvironment
                    .getApplication()
                    .getSharedPreferences("enforced_policy_same_runtime", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val tracker = EnforcedAttachmentPolicyAccounts { prefs }
            val bootReads = mutableListOf<String>()
            val first = summary("work", "11".repeat(32), signedOut = false)
            val replaced = summary("work", "22".repeat(32), signedOut = false)
            enforceForAccounts(tracker, runtime, listOf(first), bootReads)
            enforceForAccounts(tracker, runtime, listOf(replaced), bootReads)
            assertEquals(listOf("work", "work"), bootReads)
        }

    /** Verifies late confirmations from a superseded runtime or after a concurrent forget do not persist markers. */
    @Test
    fun staleRuntimeAndConcurrentForgetFenceConfirmAccount() {
        val prefs =
            RuntimeEnvironment
                .getApplication()
                .getSharedPreferences("enforced_policy_fence", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val tracker = EnforcedAttachmentPolicyAccounts { prefs }
        val acct = summary("acct-race", "aa".repeat(32), signedOut = false)
        val oldRuntime = Any()
        val newRuntime = Any()

        // Superseded runtime must write neither in-memory state nor SharedPreferences.
        var oldGen = 0L
        assertEquals(listOf(acct), tracker.pendingSignedIn(oldRuntime, listOf(acct)) { oldGen = it })
        assertEquals(emptyList<AccountSummaryFfi>(), tracker.pendingSignedIn(newRuntime, emptyList()))
        tracker.confirmAccount(oldRuntime, acct, oldGen)
        assertFalse(prefs.contains(attachmentPolicyEnforcedKey(acct.label)))
        assertEquals(listOf(acct), tracker.pendingSignedIn(newRuntime, listOf(acct)))

        // Concurrent forget during suspension invalidates the captured generation.
        var liveGen = 0L
        assertEquals(listOf(acct), tracker.pendingSignedIn(newRuntime, listOf(acct)) { liveGen = it })
        tracker.forget(listOf(acct.label))
        tracker.confirmAccount(newRuntime, acct, liveGen)
        assertFalse(prefs.contains(attachmentPolicyEnforcedKey(acct.label)))
        assertEquals(listOf(acct), tracker.pendingSignedIn(newRuntime, listOf(acct)))
    }

    /** Verifies a policy read completing after Sign Out & Wipe cleanup cannot write the wiped marker back. */
    @Test
    fun latePolicyReadCompletingAfterWipeCannotRestorePersistedMarker() =
        runTest {
            val prefs =
                RuntimeEnvironment
                    .getApplication()
                    .getSharedPreferences("enforced_policy_wipe_race", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val tracker = EnforcedAttachmentPolicyAccounts { prefs }
            val wiped = summary("wiped-acct", "dd".repeat(32), signedOut = false)
            var capturedGeneration = 0L
            val pending = tracker.pendingSignedIn(runtime, listOf(wiped)) { capturedGeneration = it }
            assertEquals(listOf(wiped), pending)

            // Simulate a post-create policy read still suspended when wipe invalidates the tracker
            // epoch while leaving the persisted marker intact for synchronous residue cleanup commit.
            val key = attachmentPolicyEnforcedKey(wiped.label)
            prefs.edit().putString(key, attachmentPolicyEnforcedValue(wiped.accountIdHex)).commit()
            enforceAppOwnedAttachmentAcquisitionPolicy(
                accountRefs = pending.map(AccountSummaryFfi::label),
                readPolicy = {
                    tracker.forget(listOf(wiped.label), removePersisted = false)
                    assertTrue(prefs.contains(key))
                    prefs.edit().remove(key).commit()
                    AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                },
                writePolicy = { _, _ -> },
                onEnforced = { tracker.confirmAccount(runtime, wiped, capturedGeneration) },
            )
            assertFalse(prefs.contains(key))
            assertEquals(listOf(wiped), tracker.pendingSignedIn(runtime, listOf(wiped)))
        }

    /** Verifies version changes, reused labels, removals, and direct creation/import forget force re-checks. */
    @Test
    fun persistedMarkerFailsClosedOnVersionChangeIdentityChangeOrRemoval() =
        runTest {
            val prefs =
                RuntimeEnvironment
                    .getApplication()
                    .getSharedPreferences("enforced_policy_failclosed", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val acct = summary("work:1", "11".repeat(32), signedOut = false)
            val tracker1 = EnforcedAttachmentPolicyAccounts { prefs }
            val bootReads = mutableListOf<String>()
            enforceForAccounts(tracker1, Any(), listOf(acct), bootReads)
            assertEquals(listOf("work:1"), bootReads)

            // Older policy version forces re-verification.
            prefs.edit().putString(attachmentPolicyEnforcedKey("work:1"), "0:${"11".repeat(32)}").commit()
            val tracker2 = EnforcedAttachmentPolicyAccounts { prefs }
            enforceForAccounts(tracker2, Any(), listOf(acct), bootReads)
            assertEquals(listOf("work:1", "work:1"), bootReads)

            // Reusing label with a different accountIdHex forces re-verification.
            val recreated = acct.copy(accountIdHex = "22".repeat(32))
            val tracker3 = EnforcedAttachmentPolicyAccounts { prefs }
            enforceForAccounts(tracker3, Any(), listOf(recreated), bootReads)
            assertEquals(listOf("work:1", "work:1", "work:1"), bootReads)

            // Missing from full list prunes the persisted marker; returning re-reads.
            val tracker4 = EnforcedAttachmentPolicyAccounts { prefs }
            enforceForAccounts(tracker4, Any(), emptyList(), bootReads)
            assertFalse(prefs.contains(attachmentPolicyEnforcedKey("work:1")))
            enforceForAccounts(tracker4, Any(), listOf(recreated), bootReads)
            assertEquals(4, bootReads.size)

            // Direct forget (identity creation/import) clears persisted marker too.
            tracker4.forget(listOf("work:1"))
            assertFalse(prefs.contains(attachmentPolicyEnforcedKey("work:1")))
        }

    /** Verifies AccountResidueStores matches compound attachment-policy keys including labels with colons. */
    @Test
    fun mainPreferenceAccountKeyMatchesCompoundPolicyKeyWithColons() {
        val label = "work:colon"
        val key = attachmentPolicyEnforcedKey(label)
        assertTrue(mainPreferenceAccountKey(key, AccountResidueMatch.departing(label, "11".repeat(32))))
        assertFalse(mainPreferenceAccountKey(key, AccountResidueMatch.departing("other", "22".repeat(32))))
        val present = listOf(summary(label, "11".repeat(32), signedOut = false))
        assertFalse(mainPreferenceAccountKey(key, AccountResidueMatch.absentFrom(present)))
        assertTrue(mainPreferenceAccountKey(key, AccountResidueMatch.absentFrom(emptyList())))
    }

    /** Enforces attachment policy for pending signed-in accounts and records each native read. */
    private suspend fun enforceForAccounts(
        tracker: EnforcedAttachmentPolicyAccounts,
        owner: Any,
        accounts: List<AccountSummaryFfi>,
        recordedReads: MutableList<String>,
    ) {
        var capturedGeneration = 0L
        val pending = tracker.pendingSignedIn(owner, accounts) { capturedGeneration = it }
        val byLabel = pending.associateBy(AccountSummaryFfi::label)
        enforceAppOwnedAttachmentAcquisitionPolicy(
            accountRefs = pending.map(AccountSummaryFfi::label),
            readPolicy = { ref ->
                recordedReads += ref
                policies.getOrPut(ref) { AttachmentDownloadPolicyFfi(false, 2_000uL, 300uL, 40uL) }
            },
            writePolicy = { ref, policy -> policies[ref] = policy },
            onEnforced = { ref -> byLabel[ref]?.let { tracker.confirmAccount(owner, it, capturedGeneration) } },
        )
    }

    /** Builds a minimal local-signing AccountSummaryFfi fixture. */
    private fun summary(
        label: String,
        accountIdHex: String,
        signedOut: Boolean,
    ): AccountSummaryFfi =
        AccountSummaryFfi(
            label = label,
            accountIdHex = accountIdHex,
            localSigning = true,
            externalSigning = false,
            signedOut = signedOut,
            running = !signedOut,
            unlinked = false,
        )
}
