package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSetupRecoveryTest {
    @Test
    fun eachAccountSetupStateGetsItsOwnOutcome() {
        val mapped =
            listOf(
                MarmotKitException.AccountSetupRetryRequired(),
                MarmotKitException.AccountSetupKeyPackageRecoveryAvailable(),
                MarmotKitException.AccountSetupResetNotApplicable(),
                MarmotKitException.AccountSetupRecoveryRequired(),
            ).map(::identityImportOutcome)
        assertEquals(
            listOf(
                IdentityImportOutcome.SetupRetryRequired,
                IdentityImportOutcome.SetupKeyPackageRecoveryAvailable,
                IdentityImportOutcome.SetupResetNotApplicable,
                IdentityImportOutcome.SetupRecoveryRequired,
            ),
            mapped,
        )
        assertEquals("account-setup states must not collapse onto one outcome", 4, mapped.toSet().size)
    }

    /** MDK's refusal to sign in an unlinked profile keeps its meaning instead of reading as a bad key. */
    @Test
    fun anUnlinkedRefusalKeepsItsMeaning() {
        val refusal = MarmotKitException.AccountUnlinked("work")
        assertEquals(IdentityImportOutcome.Unlinked("work"), identityImportOutcome(refusal))
    }

    @Test
    fun untypedEngineFailuresStayGeneric() {
        assertEquals(IdentityImportOutcome.Failed, identityImportOutcome(MarmotKitException.Runtime("boom")))
        assertEquals(IdentityImportOutcome.Failed, identityImportOutcome(IllegalStateException("boom")))
    }

    /**
     * The remote-signer login reaches the shared import activation through this AppState forward, and no test drives
     * a remote-signer login to activation. `ImportedIdentitySetupRoutingTest` owns the activation itself.
     */
    @Test
    fun appStateForwardsImportedIdentityActivation() {
        val appState = mainSource("state/AppState.kt")
        assertTrue(
            "identityImport.activateImportedIdentity(summary, expectedRuntime, expectedEpoch, expectedSelection)" in
                appState,
        )
    }

    /**
     * The imported identity's activation request carries the import's runtime-ownership predicate, so a runtime
     * replaced between the selection check and activation cannot activate the stale import. No test replaces the
     * runtime at that point.
     */
    @Test
    fun importedIdentityActivationChecksItsRuntime() {
        val import = mainSource("state/AppIdentityImport.kt")
        assertTrue("AccountSessionActivationRequest(summary.label, shouldActivate = ownsRuntime)" in import)
    }

    @Test
    fun standaloneResetApiIsNotWired() {
        val offenders =
            mainKotlinFiles()
                .filter { it.readText().contains("resetIncompleteAccountSetup") }
                .map { it.path }
        assertTrue(
            "the one-call recovery covers this flow, so the reset API stays unwired: $offenders",
            offenders.isEmpty(),
        )
    }
}
