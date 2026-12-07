package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

class AttachmentPolicyStartupOrderingTest {
    /**
     * Existing accounts are contained inside the account lifetime, before native start, and the start-to-listener gap
     * does no policy I/O. That start finishes before readiness is published, and that the listener follows readiness
     * with no dispatch hop, are owned by `StartupChatListPrefetchTest#failedRuntimeStartCancelsThePendingPrefetch` and
     * `NotificationStartupOrderingTest#coldBootstrapHasNoPostStartListenerDispatchGap`.
     */
    @Test
    fun existingAccountsAreContainedBeforeStart() {
        val appState = source("AppState.kt").readText()
        // The wrapper is an expression body, so read its declaration up to the locked implementation.
        val wrapper =
            appState
                .substringAfter("fun startBootstrapRuntime(")
                .substringBefore("fun startBootstrapRuntimeLocked(")
        assertOrdered(wrapper, "withAccountLifetime", "startBootstrapRuntimeLocked()")
        // Runtime construction lives in the locked opener's expression body, so read through to the next helper.
        val bootstrap =
            appState
                .substringAfter("fun startBootstrapRuntimeLocked(")
                .substringBefore("fun startMarmotWithNotificationListener(")
        assertOrdered(
            bootstrap,
            "enforceAppOwnedAttachmentAcquisitionForKnownAccounts()",
            "startMarmotWithNotificationListener(runtime)",
        )
        val body = appState.functionBody("startMarmotWithNotificationListener")
        assertTrue(
            "post-start policy I/O would reopen the admission race",
            !body.contains("enforceAppOwnedAttachmentAcquisition"),
        )
    }

    /**
     * Identity creation runs inside the current account lifetime, a replaced runtime's receipt does no policy I/O,
     * and the profile form contains the account before accepting it. On the direct path, qualification calling the
     * policy owner is owned by
     * `ExternalSignerSignOutLifecycleTest#retainedCreationReceiptCannotQualifyOrActivateAfterPublicWipe`, and the
     * create, qualify and accept order by `IdentityCreationFlowTest#directCreationRetriesPolicyForTheSameReceipt`.
     */
    @Test
    fun createdIdentitiesAreContainedBeforeActivation() {
        val adapter = source("AppProfileSignUp.kt").readText()
        val create = adapter.functionBody("createOwnedIdentity")
        assertOrdered(create, "withCurrentAccountLifetime", "createIdentityWithBootstrapRelays()")
        assertOrdered(create, "withCurrentAccountLifetime", "createNamedIdentity(initialProfile)")
        val qualify = adapter.functionBody("qualifyOwnedIdentity")
        assertOrdered(qualify, "ownsCreatingRuntime(summary)", "enforceAppOwnedAttachmentAcquisitionPolicy")

        val profileSignUp = adapter.functionBody("begin")
        assertTrue(profileSignUp.contains("createOwnedIdentity("))
        assertTrue(profileSignUp.contains("qualify ="))
        val qualification = profileSignUp.substringAfter("qualify =").substringBefore("accept =")
        assertOrdered(qualification, "runCatchingCancellable", "qualifyOwnedIdentity(account)")
        assertOrdered(qualification, "qualifyOwnedIdentity(account)", "presentFailure")
        assertOrdered(qualification, "presentFailure", "getOrThrow()")
    }

    /**
     * Imported identities are contained, then refreshed, before activation, and every refresh lists accounts through
     * the policy-aware reader. The Amber path's signer registration and activation are owned by
     * `ImportedIdentitySetupRoutingTest#amberImportKeepsPendingSetup`. Their order is a data dependency: each step
     * takes the account summary the previous one returns.
     */
    @Test
    fun importedIdentitiesAreContainedBeforeActivation() {
        val imported = source("AppIdentityImport.kt").readText().functionBody("activateImportedIdentity")
        assertOrdered(imported, "enforceAppOwnedAttachmentAcquisitionPolicy", "refreshAccounts()")
        assertOrdered(imported, "refreshAccounts()", "activateAccountSession(")

        val refresh = source("AppState.kt").readText().functionBody("refreshAccountSnapshot")
        assertTrue(refresh.contains("listAccountsWithAppAttachmentPolicy()"))
    }

    /** Asserts two source markers occur in the required safety order. */
    private fun assertOrdered(
        body: String,
        first: String,
        second: String,
    ) {
        val firstIndex = body.indexOf(first)
        val secondIndex = body.indexOf(second)
        assertTrue("expected $first before $second", firstIndex >= 0 && secondIndex > firstIndex)
    }

    /** Returns one production state source file from the app module test working directory. */
    private fun source(name: String): File = appModuleFile("src/main/java/dev/ipf/whitenoise/android/state/$name")

}
