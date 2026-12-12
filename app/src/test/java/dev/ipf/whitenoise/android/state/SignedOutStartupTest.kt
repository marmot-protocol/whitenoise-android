package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.SignerOp
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.amber.testProviderInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SignedOutStartupTest {
    @Test
    fun allSignedOutProfilesRemainOnboardingAcrossRepeatedBootstrap() =
        runBlocking {
            val accounts =
                listOf(account("local", signedOut = true), account("amber", signedOut = true, external = true))
            withFixture(accounts) { fixture ->
                assertOnboardingWithRetainedProfiles(fixture, accounts)
                fixture.bootstrap()
                fixture.ensureNotificationRuntimeStarted()
                assertOnboardingWithRetainedProfiles(fixture, accounts)
                assertEquals(1, fixture.runtimeStartCalls.get())
                assertEquals(1, fixture.subscriptionCalls.get())
                assertEquals(1, fixture.signerRegistrationCalls.get())
            }
        }

    @Test
    fun endedRemoteSignerPairingIsNotTakenForAnAmberAccount() =
        runBlocking {
            val preferences =
                RuntimeEnvironment.getApplication().getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            assertTrue(preferences.edit().putStringSet("remote_signer_accounts", setOf("remote")).commit())
            try {
                val accounts = listOf(account("amber", external = true), account("remote", external = true))
                withFixture(accounts, selected = "amber") { fixture ->
                    assertEquals("only the Amber account gets a callback", 1, fixture.signerRegistrationCalls.get())
                    assertEquals(
                        RemoteSignerHealth.PairingEnded,
                        fixture.appState.remoteSigners
                            .status("remote")
                            ?.health,
                    )
                    assertNull(fixture.appState.remoteSigners.status("amber"))
                }
            } finally {
                preferences.edit().remove("remote_signer_accounts").commit()
            }
        }

    @Test
    fun restoredRemoteSignerKeepsItsSessionWhenAmberResumeFails() =
        runBlocking {
            val accounts = listOf(account("amber", external = true), account("remote", external = true))
            withFixture(
                accounts,
                onNip46Resume = {
                    if (it == "remote") true else throw MarmotKitException.Nip46(Nip46ErrorFfi.Storage())
                },
            ) { fixture ->
                assertEquals(1, fixture.signerRegistrationCalls.get())
                assertEquals(
                    RemoteSignerHealth.Paired,
                    fixture.appState.remoteSigners
                        .status("remote")
                        ?.health,
                )
                assertNull(fixture.appState.remoteSigners.status("amber"))
            }
        }

    @Test
    fun noSavedSelectionDoesNotReactivateTheRetainedProfile() =
        runBlocking {
            val accounts = listOf(account("retained", signedOut = true))
            withFixture(accounts, selected = null) { assertOnboardingWithRetainedProfiles(it, accounts) }
        }

    @Test
    fun configuredSignedInProfileStillRestoresNormally() =
        runBlocking {
            val accounts = listOf(account("old", signedOut = true), account("other"), account("selected"))
            withFixture(accounts, selected = "selected") { assertReadyActive(it, "selected") }
        }

    @Test
    fun signedOutSavedSelectionFallsBackToSignedInProfile() =
        runBlocking {
            withFixture(listOf(account("old", signedOut = true), account("available"))) {
                assertReadyActive(it, "available")
            }
        }

    @Test
    fun missingSavedSelectionSkipsSignedOutProfiles() =
        runBlocking {
            withFixture(listOf(account("old", signedOut = true), account("available")), selected = "removed") {
                assertReadyActive(it, "available")
            }
        }

    @Test
    fun signedInNonRunningAmberProfileRemainsEligible() =
        runBlocking {
            withFixture(listOf(account("amber", external = true))) { fixture ->
                assertReadyActive(fixture, "amber")
                assertEquals(1, fixture.signerRegistrationCalls.get())
            }
        }

    @Test
    fun explicitLocalProfileReactivationStillWorks() = verifyExplicitReactivation(external = false)

    @Test
    fun explicitAmberProfileReactivationStillWorks() = verifyExplicitReactivation(external = true)

    @Test
    fun plainSignOutAndReactivationPreservesAmberSignerBinding() =
        runBlocking {
            val context: Application = RuntimeEnvironment.getApplication()
            installAmberResumptionFixture(context, "retained", "resumed-cipher")
            val accounts = CopyOnWriteArrayList(listOf(account("retained", signedOut = false, external = true)))
            try {
                withFixture(
                    accounts = accounts,
                    onSignOutAccount = { label ->
                        assertEquals("retained", label)
                        accounts[0] = accounts.single().copy(signedOut = true, running = false)
                    },
                    onSignInAccount = { label ->
                        assertEquals("retained", label)
                        accounts[0] = accounts.single().copy(signedOut = false, running = true)
                    },
                ) { fixture ->
                    assertEquals(AppPhase.Ready, fixture.appState.phase)
                    val completion =
                        fixture.runWithMainLooperPumping {
                            withContext(Dispatchers.Main.immediate) { fixture.appState.signOutActiveAccount() }
                        }
                    assertEquals(SignOutCompletion.Complete, completion)
                    assertEquals(AppPhase.Onboarding, fixture.appState.phase)
                    assertEquals(Nip55.AMBER_PACKAGE, Nip55.savedSignerPackage(context, "retained"))

                    reactivateAndWait(fixture, onMain = true)
                    assertEquals(AppPhase.Ready, fixture.appState.phase)
                    assertEquals("retained", fixture.appState.activeAccountRef)
                    val signer = checkNotNull(fixture.registeredExternalSigners["retained"])
                    assertEquals("resumed-cipher", signer.nip44Encrypt("peer", "hello"))
                }
            } finally {
                Nip55.clearAllSignerPackages(context)
                ShadowContentResolver.reset()
            }
        }

    private fun installAmberResumptionFixture(
        context: Application,
        accountPubkey: String,
        ciphertext: String,
    ) {
        val authority = "${Nip55.AMBER_PACKAGE}.${SignerOp.Nip44Encrypt.contentAuthoritySuffix}"
        context.installSigner(
            Nip55.AMBER_PACKAGE,
            AMBER_CERT,
            providers = arrayOf(testProviderInfo(Nip55.AMBER_PACKAGE, authority)),
        )
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("${Nip55.SCHEME}:")).setPackage(Nip55.AMBER_PACKAGE),
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        packageName = Nip55.AMBER_PACKAGE
                        name = "${Nip55.AMBER_PACKAGE}.SignerActivity"
                    }
            },
        )
        ShadowContentResolver.registerProviderInternal(authority, StaticNip55ResultProvider(ciphertext))
        assertTrue(Nip55.saveSignerPackage(context, accountPubkey, Nip55.AMBER_PACKAGE))
    }

    @Test
    fun failedExplicitReactivationKeepsOnboardingAndRetainedProfile() =
        runBlocking {
            val accounts = listOf(account("retained", signedOut = true))
            withFixture(accounts, signInFailure = IllegalStateException("synthetic sign-in failure")) { fixture ->
                reactivateAndWait(fixture)
                assertEquals(listOf("retained"), fixture.signInRequests.toList())
                assertEquals(AppPhase.Onboarding, fixture.appState.phase)
                assertNull(fixture.appState.activeAccountRef)
                assertEquals(accounts, fixture.appState.accounts)
            }
        }

    private fun verifyExplicitReactivation(external: Boolean) =
        runBlocking {
            val accounts = CopyOnWriteArrayList(listOf(account("retained", signedOut = true, external = external)))
            withFixture(
                accounts = accounts,
                onSignInAccount = { label ->
                    assertEquals("retained", label)
                    accounts[0] = accounts.single().copy(signedOut = false, running = true)
                },
            ) { fixture ->
                assertOnboardingWithRetainedProfiles(fixture, accounts)
                assertEquals(if (external) 1 else 0, fixture.signerRegistrationCalls.get())
                reactivateAndWait(fixture)
                assertEquals(listOf("retained"), fixture.signInRequests.toList())
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals("retained", fixture.appState.activeAccountRef)
                assertTrue(fixture.appState.accounts.none { it.signedOut })
            }
        }

    private fun assertReadyActive(
        fixture: NotificationBootstrapTestFixture,
        ref: String,
    ) {
        assertEquals(AppPhase.Ready, fixture.appState.phase)
        assertEquals(ref, fixture.appState.activeAccountRef)
        assertTrue(fixture.signInRequests.isEmpty())
    }

    private suspend fun reactivateAndWait(
        fixture: NotificationBootstrapTestFixture,
        onMain: Boolean = false,
    ) {
        fixture.runWithMainLooperPumping {
            if (onMain) {
                withContext(Dispatchers.Main.immediate) { fixture.appState.reactivateRetainedAccount("retained") }
            } else {
                fixture.appState.reactivateRetainedAccount("retained")
            }
            withTimeout(5_000L) {
                while (fixture.appState.retainedAccountReactivationRef != null) delay(1L)
            }
        }
    }

    private fun assertOnboardingWithRetainedProfiles(
        fixture: NotificationBootstrapTestFixture,
        accounts: List<AccountSummaryFfi>,
    ) {
        assertEquals(AppPhase.Onboarding, fixture.appState.phase)
        assertNull(fixture.appState.activeAccountRef)
        val context: Application = RuntimeEnvironment.getApplication()
        assertFalse(context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE).contains("active_account"))
        assertNull(fixture.appState.localNotificationSettings)
        assertEquals(accounts, fixture.appState.accounts)
        assertTrue(fixture.signInRequests.isEmpty())
    }

    private suspend fun withFixture(
        accounts: List<AccountSummaryFfi>,
        selected: String? = accounts.first().label,
        signInFailure: Throwable? = null,
        onSignOutAccount: ((String) -> Unit)? = null,
        onSignInAccount: ((String) -> Unit)? = null,
        onNip46Resume: ((String) -> Boolean)? = null,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        val context: Application = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val savedSelection = preferences.edit()
        if (selected == null) {
            savedSelection.remove("active_account")
        } else {
            savedSelection.putString("active_account", selected)
        }
        assertTrue(savedSelection.commit())
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = accounts,
                initialActiveAccountRef = null,
                emitStartupNotification = false,
                signInFailure = signInFailure,
                onSignOutAccount = onSignOutAccount,
                onSignInAccount = onSignInAccount,
                onNip46Resume = onNip46Resume,
            )
        try {
            fixture.bootstrap()
            block(fixture)
        } finally {
            fixture.close()
            preferences
                .edit()
                .remove("active_account")
                .remove("remote_signer_accounts")
                .commit()
        }
    }

    private fun account(
        label: String,
        signedOut: Boolean = false,
        external: Boolean = false,
    ) = AccountSummaryFfi(label, label, !external, external, signedOut, false, false)

    private class StaticNip55ResultProvider(
        private val value: String,
    ) : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(Nip55.COLUMN_RESULT)).apply { addRow(arrayOf(value)) }

        override fun getType(uri: Uri): String? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }
}
