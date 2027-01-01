package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val NSEC = "nsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"

/** Account-setup outcomes, and the selected-relays-only choice a sign-in carries through its retries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountSetupRecoveryTest {
    /**
     * A restricted nsec sign-in carries the choice to staged setup and the legacy login, again on the retry that
     * the retry-required outcome asks for, and to consented recovery.
     */
    @Test
    fun restrictedSignInKeepsTheChoiceAcrossItsRetryAndRecovery() =
        runBlocking {
            val engine = RecordingIdentityLoginCalls(loginFails = { MarmotKitException.AccountSetupRetryRequired() })
            val import = signInTestAppState(ApplicationProvider.getApplicationContext(), engine).identityImport
            repeat(2) {
                assertEquals(
                    IdentityImportOutcome.SetupRetryRequired,
                    import.importIdentity(NSEC, selectedRelaysOnly = true),
                )
            }
            assertEquals(
                IdentityImportOutcome.Failed,
                import.recoverIncompleteIdentitySetup(NSEC, selectedRelaysOnly = true),
            )
            assertEquals(listOf(true, true), engine.setupBeginSelections)
            assertEquals(listOf(true, true), engine.logins.map(LoginCall::selectedRelaysOnly))
            assertEquals(listOf(true), engine.recoveries.map(RecoveryCall::selectedRelaysOnly))
        }

    /** Returning to sign-in after a failed attempt takes a fresh choice for each submitted identity. */
    @Test
    fun anotherAttemptUsesItsOwnDirectoryChoice() =
        runBlocking {
            val engine = RecordingIdentityLoginCalls(loginFails = { MarmotKitException.AccountSetupRetryRequired() })
            val entry = signInTestAppState(ApplicationProvider.getApplicationContext(), engine).identityImport
            entry.importIdentity(NSEC, selectedRelaysOnly = true)
            entry.importIdentity(NSEC, selectedRelaysOnly = false)
            assertEquals(listOf(true, false), engine.logins.map(LoginCall::selectedRelaysOnly))
        }

    /** A sign-in without the choice keeps ordinary setup, which MDK lets use public indexers. */
    @Test
    fun ordinarySignInLeavesTheChoiceOff() =
        runBlocking {
            val engine = RecordingIdentityLoginCalls(loginFails = { MarmotKitException.AccountSetupRetryRequired() })
            val import = signInTestAppState(ApplicationProvider.getApplicationContext(), engine).identityImport
            import.importIdentity(NSEC)
            import.recoverIncompleteIdentitySetup(NSEC)
            assertEquals(listOf(false), engine.setupBeginSelections)
            assertEquals(listOf(false), engine.logins.map(LoginCall::selectedRelaysOnly))
            assertEquals(listOf(false), engine.recoveries.map(RecoveryCall::selectedRelaysOnly))
        }

    /** Consented recovery is a key-entry sign-in too, so the key's saved copy is recorded once MDK accepts it. */
    @Test
    fun consentedRecoveryRecordsTheEnteredKeyAsSaved() =
        runBlocking {
            val recovered = AccountSummaryFfi("recovered", "cd".repeat(32), true, false, false, true, false)
            val recording = RecordingIdentityLoginCalls(loginFails = { MarmotKitException.AccountSetupRetryRequired() })
            val engine =
                object : IdentityLoginCalls by recording {
                    /** MDK accepts the entered key and returns the recovered account. */
                    override suspend fun loginRecoveringIncompleteSetup(
                        nsec: String,
                        relays: List<String>,
                        keyPackageRelays: List<String>,
                        acknowledgePossibleKeyPackageOrphan: Boolean,
                        selectedRelaysOnly: Boolean,
                    ) = recovered
                }
            val state = signInTestAppState(ApplicationProvider.getApplicationContext(), engine)
            // Activation has no JVM stand-in, so the sign-in still ends as a failure after MDK accepted the key.
            state.identityImport.recoverIncompleteIdentitySetup(NSEC)
            assertEquals(PrivateKeyReminderStage.Saved, state.privateKeyReminders.stage(recovered.accountIdHex))
        }

    /** Each MDK account-setup state maps to its own sign-in outcome. */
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

    /** Untyped and non-engine failures stay the generic sign-in failure. */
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
        val runtimeGuard =
            Regex("""AccountSessionActivationRequest\(\s*summary\.label,\s*shouldActivate = ownsRuntime[,)]""")
        assertTrue(
            "The import activation request uses the runtime ownership check",
            runtimeGuard.containsMatchIn(import),
        )
    }

    /** The one-call recovery keeps MDK's standalone reset API out of the app. */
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
