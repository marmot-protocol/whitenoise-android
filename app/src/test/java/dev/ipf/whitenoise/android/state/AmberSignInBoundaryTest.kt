package dev.ipf.whitenoise.android.state

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ExternalAccountSignerFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.AMBER_RECONNECT_CHALLENGE_KIND
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.SignerOp
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.amber.testProviderInfo
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Exercises the actual Amber sign-in failure boundary with an isolated native runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AmberSignInBoundaryTest {
    @After
    fun clearBindings() {
        ShadowContentResolver.reset()
        Nip55.clearAllSignerPackages(ApplicationProvider.getApplicationContext())
    }

    /** A newer accepted selection during the signer UI retires the original Amber action before native sign-in work. */
    @Test
    fun newerSelectionDuringSignerWaitPreventsNativeAmberWork() =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.installSigner(SIGNER_A, AMBER_CERT)
            context.installSigner(SIGNER_B, OTHER_CERT)
            context.registerSignerHandler(SIGNER_A)
            context.registerSignerHandler(SIGNER_B)
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            fixture.state.amberPublicKeyRequest = {
                runBlocking { fixture.state.accountSession.publishCreatedIdentity("replacement") {} }
                AmberPublicKeyResult(ACCOUNT_ID, SIGNER_B)
            }
            val result = runCatching { fixture.state.loginWithAmber() }
            assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertEquals(listOf("listAccounts"), fixture.calls.toList())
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
            context.registerSignerHandler(SIGNER_A)
            context.registerSignerHandler(SIGNER_B)
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_B)

            fixture.state.loginWithAmber()

            assertEquals(
                listOf("listAccounts", "accountIdHex", "listAccounts", "beginExternalSignerOnboarding"),
                fixture.calls.toList(),
            )
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
        }

    /** Reconnecting setup with a mismatched pubkey never overwrites either account's saved signer binding. */
    @Test
    fun setupReconnectWithMismatchedPubkeyLeavesExistingBindingsUntouched() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.installSigner(SIGNER_A, AMBER_CERT)
            context.installSigner(SIGNER_B, OTHER_CERT)
            context.registerSignerHandler(SIGNER_A)
            context.registerSignerHandler(SIGNER_B)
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

    /**
     * Unpinned setup reconnect refuses forged signatures, tampered challenge nonces, and stale setup mounts
     * without persisting a signer pin or registering the signer.
     */
    @Test
    fun setupReconnectRejectsForgedTamperedOrStaleChallengeWithoutPersistingPin() =
        runBlocking {
            val (context, provider, fixture) = setupChallengeReconnectFixture()

            val badSigFailure =
                runCatching {
                    fixture.state.reconnectSetupSigner(
                        runtime = fixture.state.marmot(),
                        account = ACCOUNT_ID,
                        isMountCurrent = { true },
                        verifyChallengeEvent = { false },
                    )
                }.exceptionOrNull()
            assertTrue(badSigFailure is MarmotKitException.Runtime)
            assertEquals(listOf("accountIdHex"), fixture.calls.toList())
            assertNull("forged signature must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))

            provider.tamperNonce = true
            val tamperedNonceFailure =
                runCatching {
                    fixture.state.reconnectSetupSigner(
                        runtime = fixture.state.marmot(),
                        account = ACCOUNT_ID,
                        isMountCurrent = { true },
                        verifyChallengeEvent = { true },
                    )
                }.exceptionOrNull()
            assertTrue(tamperedNonceFailure is MarmotKitException.Runtime)
            assertNull("tampered nonce must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))

            provider.tamperNonce = false
            var mountCurrent = true
            val cancelled =
                runCatching {
                    fixture.state.reconnectSetupSigner(
                        runtime = fixture.state.marmot(),
                        account = ACCOUNT_ID,
                        isMountCurrent = { mountCurrent },
                        verifyChallengeEvent = {
                            mountCurrent = false
                            true
                        },
                    )
                }.exceptionOrNull()
            assertTrue(cancelled is CancellationException)
            assertNull("stale mount must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))
        }

    /**
     * Unpinned setup reconnect verifies a fresh signed kind-450 challenge and persists package + certificate pin
     * immediately before registering the signer / retrying onboarding.
     */
    @Test
    fun setupReconnectVerifiesFreshChallengeAndCommitsPinBeforeOnboardingRetry() =
        runBlocking {
            val (context, _, fixture) = setupChallengeReconnectFixture()
            var verifiedEvent: NostrEvent? = null
            fixture.state.reconnectSetupSigner(
                runtime = fixture.state.marmot(),
                account = ACCOUNT_ID,
                isMountCurrent = { true },
                verifyChallengeEvent = { event ->
                    verifiedEvent = event
                    true
                },
            )

            assertEquals(listOf("accountIdHex", "registerExternalSigner"), fixture.calls.toList())
            assertEquals(AMBER_RECONNECT_CHALLENGE_KIND, verifiedEvent?.kind)
            assertEquals(ACCOUNT_ID, verifiedEvent?.pubkey)
            assertTrue(verifiedEvent?.firstTagValue("challenge").orEmpty().length == 64)
            assertEquals(SIGNER_B, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertEquals(
                Nip55.readSignerCertificatePin(context, SIGNER_B),
                Nip55.savedSignerCertificate(context, ACCOUNT_ID),
            )
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, OTHER_ACCOUNT_ID))
        }

    /**
     * When App Lock = Immediately locks the app after get_public_key and the interactive proof prompt is rejected by
     * the launch guard, retrying within the same setup mount resumes directly at the signature step without repeating
     * get_public_key, and saves the pin only after the proof verifies (#5126).
     */
    @Test
    fun setupReconnectResumesSignatureProofAfterAppLockWithoutRepeatingPublicKey() =
        runBlocking {
            val (context, provider, fixture) = setupChallengeReconnectFixture()
            val pendingSelection = PendingAmberReconnectSelection()
            var publicKeyCalls = 0
            val requestKey: (String?, String?) -> AmberPublicKeyResult = { _, _ ->
                publicKeyCalls += 1
                AmberPublicKeyResult(ACCOUNT_ID, SIGNER_B)
            }

            // First attempt: ContentProvider returns null (Amber asks for signatures) while locked/no host.
            provider.returnNull = true
            val lockedFailure =
                runCatching {
                    fixture.state.reconnectSetupSigner(
                        runtime = fixture.state.marmot(),
                        account = ACCOUNT_ID,
                        isMountCurrent = { true },
                        pendingAmberReconnect = pendingSelection,
                        requestPublicKey = requestKey,
                        verifyChallengeEvent = { true },
                    )
                }.exceptionOrNull()
            assertTrue(lockedFailure is MarmotKitException.ExternalSignerUnavailable)
            assertEquals(1, publicKeyCalls)
            assertNull("unverified selection must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertNull("unverified selection must not persist cert", Nip55.savedSignerCertificate(context, ACCOUNT_ID))

            // Second attempt after unlock: resumes directly at signature proof without re-running get_public_key.
            provider.returnNull = false
            fixture.state.reconnectSetupSigner(
                runtime = fixture.state.marmot(),
                account = ACCOUNT_ID,
                isMountCurrent = { true },
                pendingAmberReconnect = pendingSelection,
                requestPublicKey = requestKey,
                verifyChallengeEvent = { true },
            )
            assertEquals("retry must resume at signature proof without repeating get_public_key", 1, publicKeyCalls)
            assertEquals(SIGNER_B, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertEquals(
                Nip55.readSignerCertificatePin(context, SIGNER_B),
                Nip55.savedSignerCertificate(context, ACCOUNT_ID),
            )
            assertTrue(fixture.registeredSigner.get() != null)
        }

    private fun setupChallengeReconnectFixture(): Triple<Context, EchoSigningChallengeProvider, Fixture> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val signAuthority = "$SIGNER_B.${SignerOp.SignEvent.contentAuthoritySuffix}"
        context.installSigner(SIGNER_A, AMBER_CERT)
        context.installSigner(SIGNER_B, OTHER_CERT, providers = arrayOf(testProviderInfo(SIGNER_B, signAuthority)))
        context.registerSignerHandler(SIGNER_A)
        context.registerSignerHandler(SIGNER_B)
        val provider = EchoSigningChallengeProvider()
        ShadowContentResolver.registerProviderInternal(signAuthority, provider)
        assertTrue(Nip55.saveSignerPackage(context, OTHER_ACCOUNT_ID, SIGNER_A))
        val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_B, installSigner = false)
        return Triple(context, provider, fixture)
    }

    /** Setup reconnect targets an existing verified pin directly and refuses cross-package replacement (#5126). */
    @Test
    fun setupReconnectTargetsPinnedSignerAndRefusesCrossPackageOrCertificateReplacement() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context.installSigner(SIGNER_A, AMBER_CERT)
            context.installSigner(SIGNER_B, OTHER_CERT)
            context.registerSignerHandler(SIGNER_A)
            context.registerSignerHandler(SIGNER_B)
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            val savedPin = checkNotNull(Nip55.savedSignerCertificate(context, ACCOUNT_ID))
            val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_A, installSigner = false)
            var capturedTarget: Pair<String?, String?>? = null

            fixture.state.reconnectSetupSigner(
                runtime = fixture.state.marmot(),
                account = ACCOUNT_ID,
                isMountCurrent = { true },
                requestPublicKey = { target, pin ->
                    capturedTarget = target to pin
                    AmberPublicKeyResult(ACCOUNT_ID, SIGNER_A)
                },
            )
            assertEquals(SIGNER_A to savedPin, capturedTarget)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertEquals(savedPin, Nip55.savedSignerCertificate(context, ACCOUNT_ID))

            // A spoofed cross-package response must be refused without overwriting the saved pin.
            val crossPkgFailure =
                runCatching {
                    fixture.state.reconnectSetupSigner(
                        runtime = fixture.state.marmot(),
                        account = ACCOUNT_ID,
                        isMountCurrent = { true },
                        requestPublicKey = { _, _ -> AmberPublicKeyResult(ACCOUNT_ID, SIGNER_B) },
                    )
                }.exceptionOrNull()
            assertTrue(crossPkgFailure is MarmotKitException.Runtime)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertEquals(savedPin, Nip55.savedSignerCertificate(context, ACCOUNT_ID))

            // A re-signed pinned package with a mismatched certificate must refuse before requesting get_public_key.
            context.installSigner(SIGNER_A, OTHER_CERT)
            var calledOnMismatch = false
            val certFailure =
                runCatching {
                    fixture.state.reconnectSetupSigner(
                        runtime = fixture.state.marmot(),
                        account = ACCOUNT_ID,
                        isMountCurrent = { true },
                        requestPublicKey = { _, _ ->
                            calledOnMismatch = true
                            AmberPublicKeyResult(ACCOUNT_ID, SIGNER_A)
                        },
                    )
                }.exceptionOrNull()
            assertTrue(certFailure is MarmotKitException.Runtime)
            assertFalse(calledOnMismatch)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertEquals(savedPin, Nip55.savedSignerCertificate(context, ACCOUNT_ID))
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
            assertEquals(listOf("listAccounts"), fixture.calls.toList())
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
            assertEquals(listOf("listAccounts"), fixture.calls.toList())
        }

    /** Verifies both failure paths never reach any account or conversation mutation. */
    private fun assertDuplicateBoundary(legacyFallback: Boolean) =
        runBlocking {
            val fixture = fixture(legacyFallback)
            fixture.state.loginWithAmber()
            // Amber's public ID triggers a fresh wipe check before either native login path.
            val stagedCalls = listOf("listAccounts", "accountIdHex", "listAccounts", "beginExternalSignerOnboarding")
            val expectedCalls = if (legacyFallback) stagedCalls + "loginExternalSigner" else stagedCalls
            assertEquals(expectedCalls, fixture.calls.toList())
            assertEquals("existing", fixture.state.activeAccountRef)
            assertEquals(listOf(fixture.existingAccount), fixture.state.accounts)
            val existingAccount = fixture.state.accounts.single()
            assertTrue(existingAccount.localSigning)
            assertFalse(existingAccount.externalSigning)
            // A refused begin never persisted a checkpoint, so the existing account stays setup-eligible.
            assertTrue(fixture.state.accountSetup.eligible(existingAccount))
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
        installSigner: Boolean = true,
    ): Fixture {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (installSigner) context.installSigner(signerPackage, AMBER_CERT)
        val account = AccountSummaryFfi("existing", ACCOUNT_ID, true, false, false, true, false)
        val calls = ConcurrentLinkedQueue<String>()
        val registeredSigner = AtomicReference<ExternalAccountSignerFfi?>()
        val marmot = fakeMarmot(account, legacyFallback, calls, registeredSigner)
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
        return Fixture(state, account, calls, registeredSigner)
    }

    private fun fakeMarmot(
        account: AccountSummaryFfi,
        legacyFallback: Boolean,
        calls: ConcurrentLinkedQueue<String>,
        registeredSigner: AtomicReference<ExternalAccountSignerFfi?>,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "listAccounts" -> listOf(account).also { calls.add(method.name) }
                "accountIdHex" -> ACCOUNT_ID.also { calls.add(method.name) }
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
                    registeredSigner.set(arguments?.getOrNull(1) as? ExternalAccountSignerFfi)
                }
                "toString" -> "AmberSignInMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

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
        val registeredSigner: AtomicReference<ExternalAccountSignerFfi?>,
    )

    private class EchoSigningChallengeProvider : ContentProvider() {
        var tamperNonce: Boolean = false
        var returnNull: Boolean = false

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            if (returnNull) return null
            val unsigned = JSONObject(projection?.firstOrNull().orEmpty())
            if (tamperNonce) {
                unsigned.put("tags", JSONArray().put(JSONArray().put("challenge").put("0".repeat(64))))
            }
            unsigned.put("id", "1".repeat(64))
            unsigned.put("sig", "2".repeat(128))
            return MatrixCursor(arrayOf(Nip55.COLUMN_EVENT)).apply { addRow(arrayOf(unsigned.toString())) }
        }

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

    private fun Context.registerSignerHandler(packageName: String) {
        val resolveInfo =
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        this.packageName = packageName
                        name = "$packageName.SignerActivity"
                    }
            }
        shadowOf(packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("${Nip55.SCHEME}:")).setPackage(packageName),
            resolveInfo,
        )
    }

    private companion object {
        const val ACCOUNT_ID = "aa000000000000000000000000000000000000000000000000000000000000aa"
        const val OTHER_ACCOUNT_ID = "bb000000000000000000000000000000000000000000000000000000000000bb"
        const val SIGNER_A = Nip55.AMBER_PACKAGE
        const val SIGNER_B = "com.example.second.signer"
        val OTHER_CERT = byteArrayOf(9, 8, 7)
    }
}
