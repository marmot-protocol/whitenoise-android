package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import org.junit.Assert.assertEquals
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
        assertEquals(
            IdentityImportOutcome.Failed,
            identityImportOutcome(MarmotKitException.Runtime("boom")),
        )
        assertEquals(IdentityImportOutcome.Failed, identityImportOutcome(IllegalStateException("boom")))
    }
}
