package dev.ipf.whitenoise.android.state

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ProviderInfo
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/** Exercises the actual Amber sign-in failure boundary with an isolated native runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AmberSignInBoundaryTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun clearBindings() {
        ShadowContentResolver.reset()
        Nip55.clearAllSignerPackages(context)
    }

    @Test
    fun newerSelectionDuringSignerWaitPreventsNativeAmberWork() =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            installTwoSigners()
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            fixture.state.amberPublicKeyRequest = {
                runBlocking { fixture.state.accountSession.publishCreatedIdentity("replacement") {} }
                AmberPublicKeyResult(ACCOUNT_ID, SIGNER_B)
            }
            assertTrue(runCatching { fixture.state.loginWithAmber() }.exceptionOrNull() is CancellationException)
            assertTrue(fixture.calls.isEmpty())
            assertNull(fixture.state.amberSignInStage)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
        }

    @Test
    fun duplicateLoginWithDifferentSignerDoesNotOverwriteExistingAccountBinding() =
        runBlocking {
            installTwoSigners()
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            fixture(legacyFallback = false, signerPackage = SIGNER_B).state.loginWithAmber()
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
        }

    @Test
    fun setupReconnectWithMismatchedPubkeyLeavesExistingBindingsUntouched() =
        runBlocking {
            installTwoSigners()
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_B)
            assertTrue(fixture.reconnectFailure(OTHER_ACCOUNT_ID) is IllegalStateException)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertNull(Nip55.savedSignerPackage(context, OTHER_ACCOUNT_ID))
        }

    @Test
    fun setupReconnectRejectsForgedTamperedOrStaleChallengeWithoutPersistingPin() =
        runBlocking {
            val (provider, fixture) = setupChallengeReconnectFixture()
            assertTrue(fixture.reconnectFailure(verify = { false }) is MarmotKitException.Runtime)
            assertEquals(listOf("accountIdHex"), fixture.calls.toList())
            assertNull("forged signature must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))

            provider.tamperNonce = true
            assertTrue(fixture.reconnectFailure(verify = { true }) is MarmotKitException.Runtime)
            assertNull("tampered nonce must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))

            provider.tamperNonce = false
            var mountCurrent = true
            val verify: (NostrEvent) -> Boolean = { true.also { mountCurrent = false } }
            val stale = fixture.reconnectFailure(isMountCurrent = { mountCurrent }, verify = verify)
            assertTrue(stale is CancellationException)
            assertNull("stale mount must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))
        }

    @Test
    fun setupReconnectVerifiesFreshChallengeAndCommitsPinBeforeOnboardingRetry() =
        runBlocking {
            val (_, fixture) = setupChallengeReconnectFixture()
            var verifiedEvent: NostrEvent? = null
            fixture.reconnect(verify = { event -> true.also { verifiedEvent = event } })
            assertEquals(listOf("accountIdHex", "registerExternalSigner"), fixture.calls.toList())
            assertEquals(AMBER_RECONNECT_CHALLENGE_KIND, verifiedEvent?.kind)
            assertEquals(ACCOUNT_ID, verifiedEvent?.pubkey)
            assertTrue(verifiedEvent?.firstTagValue("challenge").orEmpty().length == 64)
            assertPinned(SIGNER_B)
            assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, OTHER_ACCOUNT_ID))
        }

    @Test
    fun setupReconnectResumesSignatureProofAfterAppLockWithoutRepeatingPublicKey() =
        runBlocking {
            val (provider, fixture) = setupChallengeReconnectFixture()
            val pending = PendingAmberReconnectSelection()
            var publicKeyCalls = 0
            val requestKey: (String?, String?) -> AmberPublicKeyResult = { _, _ ->
                publicKeyCalls += 1
                AmberPublicKeyResult(ACCOUNT_ID, SIGNER_B)
            }
            provider.returnNull = true
            val locked = fixture.reconnectFailure(pending = pending, requestKey = requestKey, verify = { true })
            assertTrue(locked is MarmotKitException.ExternalSignerUnavailable)
            assertEquals(1, publicKeyCalls)
            assertNull("unverified selection must not persist pin", Nip55.savedSignerPackage(context, ACCOUNT_ID))
            assertNull("unverified selection must not persist cert", Nip55.savedSignerCertificate(context, ACCOUNT_ID))

            provider.returnNull = false
            fixture.reconnect(pending = pending, requestKey = requestKey, verify = { true })
            assertEquals("retry must resume at signature proof without repeating get_public_key", 1, publicKeyCalls)
            assertPinned(SIGNER_B)
            assertTrue(fixture.registeredSigner.get() != null)
        }

    @Test
    fun setupReconnectTargetsPinnedSignerAndRefusesCrossPackageOrCertificateReplacement() =
        runBlocking {
            installTwoSigners()
            assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_ID, SIGNER_A))
            val savedPin = checkNotNull(Nip55.savedSignerCertificate(context, ACCOUNT_ID))
            val fixture = fixture(legacyFallback = false, signerPackage = SIGNER_A, installSigner = false)
            var capturedTarget: Pair<String?, String?>? = null

            fixture.reconnect(requestKey = { target, pin ->
                capturedTarget = target to pin
                AmberPublicKeyResult(ACCOUNT_ID, SIGNER_A)
            })
            assertEquals(SIGNER_A to savedPin, capturedTarget)
            assertPinned(SIGNER_A, savedPin)

            val crossPkg = fixture.reconnectFailure(requestKey = { _, _ -> AmberPublicKeyResult(ACCOUNT_ID, SIGNER_B) })
            assertTrue(crossPkg is MarmotKitException.Runtime)
            assertPinned(SIGNER_A, savedPin)

            context.installSigner(SIGNER_A, OTHER_CERT)
            var calledOnMismatch = false
            val certFailure =
                fixture.reconnectFailure(requestKey = { _, _ ->
                    calledOnMismatch = true
                    AmberPublicKeyResult(ACCOUNT_ID, SIGNER_A)
                })
            assertTrue(certFailure is MarmotKitException.Runtime)
            assertFalse(calledOnMismatch)
            assertPinned(SIGNER_A, savedPin)
        }

    @Test
    fun stagedDuplicatePreservesExistingAccount() = assertDuplicateBoundary(legacyFallback = false)

    @Test
    fun legacyDuplicatePreservesExistingAccount() = assertDuplicateBoundary(legacyFallback = true)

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

    @Test
    fun unrelatedFailureRetainsGenericPresentation() =
        runBlocking {
            val fixture = fixture(legacyFallback = false)
            val err = MarmotKitException.ExternalSignerUnavailable("private account")
            fixture.state.amberPublicKeyRequest = { throw err }
            fixture.state.loginWithAmber()
            assertEquals(AppText.Resource(R.string.error_try_again), fixture.state.toast?.detail)
            assertTrue(fixture.state.toast?.copyable == true)
            assertEquals(null, fixture.state.transientNotice)
            assertNull(fixture.state.amberSignInStage)
            assertTrue(fixture.calls.isEmpty())
        }

    private fun assertPinned(
        pkg: String,
        cert: String? = Nip55.readSignerCertificatePin(context, pkg),
    ) {
        assertEquals(pkg, Nip55.savedSignerPackage(context, ACCOUNT_ID))
        assertEquals(cert, Nip55.savedSignerCertificate(context, ACCOUNT_ID))
    }

    private fun installTwoSigners(secondProviders: Array<ProviderInfo>? = null) {
        context.installSigner(SIGNER_A, AMBER_CERT)
        if (secondProviders != null) {
            context.installSigner(SIGNER_B, OTHER_CERT, providers = secondProviders)
        } else {
            context.installSigner(SIGNER_B, OTHER_CERT)
        }
        context.registerSignerHandler(SIGNER_A)
        context.registerSignerHandler(SIGNER_B)
    }

    private fun setupChallengeReconnectFixture(): Pair<EchoSigningChallengeProvider, Fixture> {
        val signAuthority = "$SIGNER_B.${SignerOp.SignEvent.contentAuthoritySuffix}"
        installTwoSigners(arrayOf(testProviderInfo(SIGNER_B, signAuthority)))
        val provider = EchoSigningChallengeProvider()
        ShadowContentResolver.registerProviderInternal(signAuthority, provider)
        assertTrue(Nip55.saveSignerPackage(context, OTHER_ACCOUNT_ID, SIGNER_A))
        return provider to fixture(legacyFallback = false, signerPackage = SIGNER_B, installSigner = false)
    }

    private fun assertDuplicateBoundary(legacyFallback: Boolean) =
        runBlocking {
            val fixture = fixture(legacyFallback)
            fixture.state.loginWithAmber()
            val expectedCalls =
                listOf("accountIdHex", "beginExternalSignerOnboarding") +
                    if (legacyFallback) listOf("loginExternalSigner") else emptyList()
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

    private fun fixture(
        legacyFallback: Boolean,
        signerPackage: String = SIGNER_A,
        installSigner: Boolean = true,
    ): Fixture {
        if (installSigner) context.installSigner(signerPackage, AMBER_CERT)
        val account = StateRecords.accountSummary("existing", ACCOUNT_ID)
        val calls = ConcurrentLinkedQueue<String>()
        val registeredSigner = AtomicReference<ExternalAccountSignerFfi?>()
        val runtime = AppMarmotRuntime(rootPath = "test", marmot = fakeMarmot(legacyFallback, calls, registeredSigner))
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
        legacyFallback: Boolean,
        calls: ConcurrentLinkedQueue<String>,
        registeredSigner: AtomicReference<ExternalAccountSignerFfi?>,
    ): MarmotInterface =
        marmotInterfaceProxy("AmberSignInMarmotFake") { name, arguments ->
            when (name) {
                "accountIdHex" -> ACCOUNT_ID.also { calls.add(name) }
                "beginExternalSignerOnboarding" -> {
                    calls.add(name)
                    val failure =
                        if (legacyFallback) {
                            MarmotKitException.OnboardingActionUnavailable()
                        } else {
                            MarmotKitException.DuplicateIdentity("private account")
                        }
                    failMarmotSuspend(arguments, failure)
                }
                "loginExternalSigner" -> {
                    calls.add(name)
                    failMarmotSuspend(arguments, MarmotKitException.DuplicateIdentity("private account"))
                }
                "registerExternalSigner" -> {
                    calls.add(name)
                    registeredSigner.set(arguments?.getOrNull(1) as? ExternalAccountSignerFfi)
                }
                else -> error("Unexpected Marmot call: $name")
            }
        }

    private data class Fixture(
        val state: WhiteNoiseAppState,
        val existingAccount: AccountSummaryFfi,
        val calls: ConcurrentLinkedQueue<String>,
        val registeredSigner: AtomicReference<ExternalAccountSignerFfi?>,
    ) {
        suspend fun reconnect(
            account: String = ACCOUNT_ID,
            isMountCurrent: () -> Boolean = { true },
            pending: PendingAmberReconnectSelection? = null,
            requestKey: ((String?, String?) -> AmberPublicKeyResult)? = null,
            verify: ((NostrEvent) -> Boolean)? = null,
        ) {
            when {
                pending != null && requestKey != null && verify != null ->
                    state.reconnectSetupSigner(state.marmot(), account, isMountCurrent, pending, requestKey, verify)
                requestKey != null ->
                    state.reconnectSetupSigner(state.marmot(), account, isMountCurrent, requestPublicKey = requestKey)
                verify != null ->
                    state.reconnectSetupSigner(state.marmot(), account, isMountCurrent, verifyChallengeEvent = verify)
                else -> state.reconnectSetupSigner(state.marmot(), account, isMountCurrent)
            }
        }

        suspend fun reconnectFailure(
            account: String = ACCOUNT_ID,
            isMountCurrent: () -> Boolean = { true },
            pending: PendingAmberReconnectSelection? = null,
            requestKey: ((String?, String?) -> AmberPublicKeyResult)? = null,
            verify: ((NostrEvent) -> Boolean)? = null,
        ): Throwable? {
            val result = runCatching { reconnect(account, isMountCurrent, pending, requestKey, verify) }
            return result.exceptionOrNull()
        }
    }

    private class EchoSigningChallengeProvider : ContentProvider() {
        var tamperNonce = false
        var returnNull = false

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            if (returnNull) return null
            val unsigned = JSONObject(projection?.firstOrNull().orEmpty())
            if (tamperNonce) unsigned.put("tags", JSONArray().put(JSONArray().put("challenge").put("0".repeat(64))))
            unsigned.put("id", "1".repeat(64)).put("sig", "2".repeat(128))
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
        ) = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0
    }

    private fun Context.registerSignerHandler(packageName: String) {
        val info =
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        this.packageName = packageName
                        name = "$packageName.SignerActivity"
                    }
            }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("${Nip55.SCHEME}:")).setPackage(packageName)
        shadowOf(packageManager).addResolveInfoForIntent(intent, info)
    }

    private companion object {
        const val ACCOUNT_ID = "aa000000000000000000000000000000000000000000000000000000000000aa"
        const val OTHER_ACCOUNT_ID = "bb000000000000000000000000000000000000000000000000000000000000bb"
        const val SIGNER_A = Nip55.AMBER_PACKAGE
        const val SIGNER_B = "com.example.second.signer"
        val OTHER_CERT = byteArrayOf(9, 8, 7)
    }
}
