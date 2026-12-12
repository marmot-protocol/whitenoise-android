package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.AmberActivityCoordinator
import dev.ipf.whitenoise.android.amber.AmberCoordinatorTestBase
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.AmberSignerRelay
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Exercises the actual Amber sign-in failure boundary with an isolated native runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AmberSignInBoundaryTest : AmberCoordinatorTestBase() {
    /** Cancel A, retry B and deliver both shapes of late cancellation plus an approval for A. Only B may proceed. */
    @Test
    fun cancelledFirstPromptDoesNotAffectRetry() =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            installAmber("6.4.0")
            registerSignerHandler(Nip55.buildGetPublicKeyIntent("probe"), SIGNER_A, "$SIGNER_A.SignerActivity")
            val owner = fixture.state.identityImport
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) { owner.loginWithAmber(cancellableFirstPrompt = true) }
            val oldId = checkLoginRelay(awaitRelayLaunch())
            assertEquals(1, fixture.state.amberSignInStage)
            withTimeout(5_000) { first.cancelAndJoin() }
            assertNull(fixture.state.amberSignInStage)
            assertNull(fixture.state.toast)
            assertNull(fixture.state.transientNotice)
            assertTrue(fixture.calls.isEmpty())

            val retry =
                launch(start = CoroutineStart.UNDISPATCHED) { owner.loginWithAmber(cancellableFirstPrompt = true) }
            val newId = checkLoginRelay(awaitLaunchCount(2).last())
            assertTrue(newId != oldId)
            val rejected = Intent().putExtra(Nip55.EXTRA_REJECTED, true)
            AmberActivityCoordinator.deliverResult(false, AmberSignerRelay.buildResultIntent(oldId, null, SIGNER_A))
            AmberActivityCoordinator.deliverResult(true, AmberSignerRelay.buildResultIntent(oldId, rejected, SIGNER_A))
            val approved = Intent().putExtra(Nip55.EXTRA_RESULT, ACCOUNT_ID).putExtra(Nip55.EXTRA_PACKAGE, SIGNER_A)
            val stale = Intent(approved).putExtra(Nip55.EXTRA_RESULT, OTHER_ACCOUNT_ID)
            AmberActivityCoordinator.deliverResult(true, AmberSignerRelay.buildResultIntent(oldId, stale, SIGNER_A))
            AmberActivityCoordinator.deliverResult(true, AmberSignerRelay.buildResultIntent(newId, approved, SIGNER_A))
            withTimeout(5_000) { retry.join() }
            assertEquals(listOf("accountIdHex", "beginExternalSignerOnboarding"), fixture.calls.toList())
            assertNull(fixture.state.amberSignInStage)
            assertEquals("existing", fixture.state.activeAccountRef)
        }

    /** Dismissing an older Add profile prompt must leave the pending Welcome action cancellable. */
    @Test fun previousDismissalPreservesWelcomeStage() = overlapAmberPrompts(approveFirst = false)

    /** Approving an older prompt must not start a proof or hide Cancel on the newer one. */
    @Test fun previousApprovalPreservesWelcomeStage() = overlapAmberPrompts(approveFirst = true)

    private fun overlapAmberPrompts(approveFirst: Boolean) =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            val state = fixture.state
            installAmber("6.4.0")
            registerSignerHandler(Nip55.buildGetPublicKeyIntent("probe"), SIGNER_A, "$SIGNER_A.SignerActivity")
            state.amberPublicKeyRequest = state.amberSigner::requestPublicKey
            val previous = launch(start = CoroutineStart.UNDISPATCHED) { state.loginWithAmber() }
            val direct = awaitRelayLaunch()
            val oldId = checkNotNull(direct.getStringExtra(Nip55.EXTRA_ID))
            val welcome =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state.identityImport.loginWithAmber(cancellableFirstPrompt = true)
                }
            try {
                val approval =
                    Intent()
                        .putExtra(Nip55.EXTRA_ID, oldId)
                        .putExtra(Nip55.EXTRA_RESULT, ACCOUNT_ID)
                        .putExtra(Nip55.EXTRA_PACKAGE, SIGNER_A)
                AmberActivityCoordinator.deliverResult(approveFirst, approval.takeIf { approveFirst })
                withTimeout(5_000) { previous.join() }
                checkLoginRelay(awaitLaunchCount(2).last())
                assertTrue(welcome.isActive)
                assertEquals(1, state.amberSignInStage)
                assertNull(state.transientNotice)
                assertNull(state.toast)
                assertTrue(fixture.calls.isEmpty())
            } finally {
                withTimeout(5_000) { welcome.cancelAndJoin() }
            }
            assertNull(state.amberSignInStage)
        }

    /** The same explicit signer and grant bundle must reach Amber through a request-specific relay. */
    private fun checkLoginRelay(launch: Intent): String {
        val id = checkNotNull(launch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        val intent = checkNotNull(launch.getParcelableExtra(AmberSignerRelay.EXTRA_SIGNER_INTENT, Intent::class.java))
        assertEquals(SIGNER_A, intent.`package`)
        assertSignerFacingLoginIntent(intent, id)
        checkNotNull(AmberSignerRelay.prepareSignerLaunch(context, id, intent))
        assertEquals(SIGNER_A, AmberSignerRelay.consumeHandledSignerPackage(id))
        return id
    }

    /** A newer accepted selection during the signer UI retires the original Amber action before native I/O. */
    @Test
    fun newerSelectionDuringSignerWaitPreventsNativeAmberWork() =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.installSigner(SIGNER_A, AMBER_CERT)
            context.installSigner(SIGNER_B, OTHER_CERT)
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            fixture.state.amberPublicKeyRequest = {
                runBlocking { fixture.state.accountSession.publishCreatedIdentity("replacement") {} }
                AmberPublicKeyResult(ACCOUNT_ID, SIGNER_B)
            }
            val result = runCatching { fixture.state.loginWithAmber() }
            assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertTrue(fixture.calls.isEmpty())
            assertNull(fixture.state.amberSignInStage)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
        }

    /** An aborted or duplicate Amber login with another signer never overwrites an existing account's binding. */
    @Test
    fun duplicateLoginWithDifferentSignerDoesNotOverwriteExistingAccountBinding() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.installSigner(SIGNER_A, AMBER_CERT)
            context.installSigner(SIGNER_B, OTHER_CERT)
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_B)

            fixture.state.loginWithAmber()

            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
        }

    /** Reconnecting setup with a mismatched pubkey never overwrites either account's saved signer binding. */
    @Test
    fun setupReconnectWithMismatchedPubkeyLeavesExistingBindingsUntouched() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.installSigner(SIGNER_A, AMBER_CERT)
            context.installSigner(SIGNER_B, OTHER_CERT)
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_B)

            val failure =
                runCatching {
                    fixture.state.reconnectSetupSigner(
                        runtime = fixture.state.marmot(),
                        account = OTHER_ACCOUNT_ID,
                        isMountCurrent = { true },
                    )
                }.exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertNull(Nip55.savedSignerPackage(context, OTHER_ACCOUNT_ID))
        }

    /** Reconnecting setup with a matching pubkey commits that canonical account's binding without touching others. */
    @Test
    fun setupReconnectWithMatchingPubkeyCommitsPerAccountBinding() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.installSigner(SIGNER_A, AMBER_CERT)
            context.installSigner(SIGNER_B, OTHER_CERT)
            assertTrue(Nip55.saveSignerPackage(context, OTHER_ACCOUNT_ID, SIGNER_A))
            val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_B)

            fixture.state.reconnectSetupSigner(
                runtime = fixture.state.marmot(),
                account = ACCOUNT_ID,
                isMountCurrent = { true },
            )

            assertEquals(listOf("accountIdHex", "registerExternalSigner"), fixture.calls.toList())
            assertEquals(SIGNER_B, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, OTHER_ACCOUNT_ID))
        }

    /** A staged duplicate keeps the imported nsec account and its data in place. */
    @Test
    fun stagedDuplicatePreservesExistingAccount() = assertDuplicateBoundary(legacyFallback = false)

    /** A legacy-login duplicate has the same account-preserving failure behavior. */
    @Test
    fun legacyDuplicatePreservesExistingAccount() = assertDuplicateBoundary(legacyFallback = true)

    /** A signer rejection remains a gentle cancellation instead of a failure report. */
    @Test
    fun signerCancellationRetainsTransientNotice() =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            fixture.state.amberPublicKeyRequest = { throw MarmotKitException.ExternalSignerRejected() }
            fixture.state.loginWithAmber()
            assertEquals(AppText.Resource(R.string.toast_amber_sign_in_cancelled), fixture.state.transientNotice?.title)
            assertNull(fixture.state.toast)
            assertNull(fixture.state.amberSignInStage)
            assertTrue(fixture.calls.isEmpty())
        }

    /** Unrelated failures retain the generic retry detail and privacy-safe report. */
    @Test
    fun unrelatedFailureRetainsGenericPresentation() =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            fixture.state.amberPublicKeyRequest = {
                throw MarmotKitException.ExternalSignerUnavailable("private account")
            }
            fixture.state.loginWithAmber()
            assertEquals(AppText.Resource(R.string.error_try_again), fixture.state.toast?.detail)
            assertTrue(fixture.state.toast?.copyable == true)
            assertEquals(null, fixture.state.transientNotice)
            assertNull(fixture.state.amberSignInStage)
            assertTrue(fixture.calls.isEmpty())
        }

    /** Verifies both failure paths never reach any account or conversation mutation. */
    private fun assertDuplicateBoundary(legacyFallback: Boolean) =
        runBlocking {
            val fixture = fixture(legacyFallback)
            fixture.state.loginWithAmber()
            val expectedCalls =
                if (legacyFallback) {
                    listOf("accountIdHex", "beginExternalSignerOnboarding", "loginExternalSigner")
                } else {
                    listOf("accountIdHex", "beginExternalSignerOnboarding")
                }
            assertEquals(expectedCalls, fixture.calls.toList())
            assertEquals("existing", fixture.state.activeAccountRef)
            assertEquals(listOf(fixture.existingAccount), fixture.state.accounts)
            val existingAccount = fixture.state.accounts.single()
            assertTrue(existingAccount.localSigning)
            assertFalse(existingAccount.externalSigning)
            val toast = fixture.state.toast
            assertEquals(AppText.Resource(R.string.amber_identity_already_added), toast?.detail)
            val report = toast?.diagnosticReport.orEmpty()
            assertTrue(report.contains("error=ALREADY_EXISTS"))
            assertTrue(report.contains("marmot=DuplicateIdentity"))
            assertNull(fixture.state.amberSignInStage)
        }

    /** Fakes only the pre-commit MDK calls; any data mutation fails the test. */
    private fun fixture(
        legacyFallback: Boolean,
        signerPackage: String = SIGNER_A,
    ): Fixture {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.installSigner(signerPackage, AMBER_CERT)
        val account = AccountSummaryFfi("existing", ACCOUNT_ID, true, false, false, true, false)
        val calls = ConcurrentLinkedQueue<String>()
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "accountIdHex" -> {
                        check(arguments?.firstOrNull() != OTHER_ACCOUNT_ID) { "A stale approval reached the runtime" }
                        calls.add(method.name)
                        ACCOUNT_ID
                    }
                    "beginExternalSignerOnboarding" -> {
                        calls.add(method.name)
                        val failure =
                            if (legacyFallback) {
                                MarmotKitException.OnboardingActionUnavailable()
                            } else {
                                MarmotKitException.DuplicateIdentity("private account")
                            }
                        failSuspendedCall(arguments, failure)
                    }
                    "loginExternalSigner" -> {
                        calls.add(method.name)
                        failSuspendedCall(arguments, MarmotKitException.DuplicateIdentity("private account"))
                    }
                    "registerExternalSigner" -> {
                        calls.add(method.name)
                        Unit
                    }
                    "toString" -> "AmberSignInMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface
        val runtime = AppMarmotRuntime(rootPath = "test", marmot = marmot)
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = listOf(account),
                activeAccountRef = account.label,
                initialMarmotRuntime = runtime,
                marmotRuntimeFactory = { runtime },
            )
        state.amberPublicKeyRequest = { AmberPublicKeyResult(ACCOUNT_ID, signerPackage) }
        return Fixture(state, account, calls)
    }

    /** Delivers a checked UniFFI error directly through the suspend continuation. */
    private fun failSuspendedCall(
        arguments: Array<out Any?>?,
        failure: MarmotKitException,
    ): Any {
        @Suppress("UNCHECKED_CAST")
        val continuation = arguments?.last() as Continuation<Any?>
        continuation.resumeWith(Result.failure(failure))
        return COROUTINE_SUSPENDED
    }

    private data class Fixture(
        val state: WhiteNoiseAppState,
        val existingAccount: AccountSummaryFfi,
        val calls: ConcurrentLinkedQueue<String>,
    )

    private companion object {
        const val ACCOUNT_ID = "aa000000000000000000000000000000000000000000000000000000000000aa"
        const val OTHER_ACCOUNT_ID = "bb000000000000000000000000000000000000000000000000000000000000bb"
        const val SIGNER_A = Nip55.AMBER_PACKAGE
        const val SIGNER_B = "com.example.second.signer"
        val OTHER_CERT = byteArrayOf(9, 8, 7)
    }
}
