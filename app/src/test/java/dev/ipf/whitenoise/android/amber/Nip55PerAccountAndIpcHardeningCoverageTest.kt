package dev.ipf.whitenoise.android.amber

import android.app.Activity
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.BadParcelableException
import android.os.Parcel
import android.os.Parcelable
import android.speech.RecognizerIntent
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.deliverDictationProviderActivityResult
import dev.ipf.whitenoise.android.functionBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Enforces Issue #5052 invariants:
 * - NIP-55 signer package and certificate pins are isolated per normalized account pubkey and committed
 *   only after pubkey validation and account commit/match.
 * - Untrusted external signer and dictation result Intents are guarded with `readableInboundIntent`,
 *   and `AmberSignerRelay` copies only allowlisted NIP-55 primitive/string extras.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Nip55PerAccountAndIpcHardeningCoverageTest : AmberCoordinatorTestBase() {
    @After
    fun resetProviders() {
        ShadowContentResolver.reset()
    }

    @Test
    fun separateAccountsRouteSigningAndLaunchChecksToTheirOwnPinnedSigner() {
        val authorityA = "$SIGNER_A.${SignerOp.Nip44Encrypt.contentAuthoritySuffix}"
        val authorityB = "$SIGNER_B.${SignerOp.Nip44Encrypt.contentAuthoritySuffix}"
        context.installSigner(SIGNER_A, AMBER_CERT, providers = arrayOf(testProviderInfo(SIGNER_A, authorityA)))
        context.installSigner(SIGNER_B, OTHER_CERT, providers = arrayOf(testProviderInfo(SIGNER_B, authorityB)))
        registerSignerHandler(Nip55.buildGetPublicKeyIntent("probe-a"), SIGNER_A, "$SIGNER_A.SignerActivity")
        registerSignerHandler(Nip55.buildGetPublicKeyIntent("probe-b"), SIGNER_B, "$SIGNER_B.SignerActivity")
        ShadowContentResolver.registerProviderInternal(authorityA, StaticResultProvider("cipher-a"))
        ShadowContentResolver.registerProviderInternal(authorityB, StaticResultProvider("cipher-b"))

        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_A, SIGNER_A))
        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_B, SIGNER_B))

        assertEquals(
            "cipher-a",
            AmberExternalSigner(context, ACCOUNT_A, approvalTimeoutMs = 500).nip44Encrypt("peer", "hi"),
        )
        assertEquals(
            "cipher-b",
            AmberExternalSigner(context, ACCOUNT_B, approvalTimeoutMs = 500).nip44Encrypt("peer", "hi"),
        )

        val validA = Nip55.buildSignEventIntent(SIGNER_A, "{}", "req-a", ACCOUNT_A)
        val crossA = Nip55.buildSignEventIntent(SIGNER_B, "{}", "req-cross-a", ACCOUNT_A)
        val crossB = Nip55.buildSignEventIntent(SIGNER_A, "{}", "req-cross-b", ACCOUNT_B)
        assertNotNull(AmberSignerRelay.prepareSignerLaunch(context, "req-a", validA))
        assertNull(AmberSignerRelay.prepareSignerLaunch(context, "req-cross-a", crossA))
        assertNull(AmberSignerRelay.prepareSignerLaunch(context, "req-cross-b", crossB))
        AmberSignerRelay.consumeHandledSignerPackage("req-a")
        AmberSignerRelay.consumeHandledSignerPackage("req-cross-a")
        AmberSignerRelay.consumeHandledSignerPackage("req-cross-b")
    }

    @Test
    fun requestPublicKeyNeverOverwritesExistingAccountBeforeCallerCommits() {
        context.installSigner(SIGNER_A, AMBER_CERT)
        context.installSigner(SIGNER_B, OTHER_CERT)
        registerSignerHandler(Nip55.buildGetPublicKeyIntent("probe"), SIGNER_B, "$SIGNER_B.SignerActivity")
        assertTrue(Nip55.saveSignerPackage(context, ACCOUNT_A, SIGNER_A))

        val result = AtomicReference<AmberPublicKeyResult>()
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                result.set(AmberSignerController(context, approvalTimeoutMs = 5_000).requestPublicKey())
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                done.countDown()
            }
        }.start()

        val relayLaunch = awaitRelayLaunch()
        val requestId = checkNotNull(relayLaunch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                AmberSignerRelay.buildResultIntent(
                    requestId,
                    Intent().putExtra(Nip55.EXTRA_RESULT, ACCOUNT_B).putExtra(Nip55.EXTRA_PACKAGE, SIGNER_B),
                    handledSignerPackage = SIGNER_B,
                ),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        failure.get()?.let { throw it }
        assertEquals(AmberPublicKeyResult(ACCOUNT_B, SIGNER_B), result.get())
        assertEquals(SIGNER_A, Nip55.savedSignerPackage(context, ACCOUNT_A))
        assertNull(Nip55.savedSignerPackage(context, ACCOUNT_B))
    }

    @Test
    fun relayBuildersCopyOnlyAllowlistedExtrasAndSurviveUnloadableParcelables() {
        val raw =
            Intent().apply {
                putExtra(Nip55.EXTRA_RESULT, "res")
                putExtra(Nip55.EXTRA_RESULTS, "[]")
                putExtra(Nip55.EXTRA_EVENT, "{}")
                putExtra(Nip55.EXTRA_SIGNATURE, "sig")
                putExtra(Nip55.EXTRA_PACKAGE, SIGNER_A)
                putExtra(Nip55.EXTRA_ID, "signer-id")
                putExtra(Nip55.EXTRA_REJECTED, true)
                putExtra(Nip55.EXTRA_AGGREGATE_RESULT, true)
                putExtra(AmberSignerRelay.EXTRA_REQUEST_ID, "spoof-relay-id")
                putExtra(AmberSignerRelay.EXTRA_LAUNCH_FAILED, true)
                putExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE, "com.spoof.signer")
                putExtra("untrusted_string", "drop-me")
                putExtra("untrusted_parcelable", ComponentName("com.spoof", "Evil"))
            }

        val relay = AmberSignerRelay.buildResultIntent("real-relay-id", raw, handledSignerPackage = SIGNER_A)
        assertEquals("res", relay.getStringExtra(Nip55.EXTRA_RESULT))
        assertEquals("[]", relay.getStringExtra(Nip55.EXTRA_RESULTS))
        assertEquals("{}", relay.getStringExtra(Nip55.EXTRA_EVENT))
        assertEquals("sig", relay.getStringExtra(Nip55.EXTRA_SIGNATURE))
        assertEquals(SIGNER_A, relay.getStringExtra(Nip55.EXTRA_PACKAGE))
        assertEquals("signer-id", relay.getStringExtra(Nip55.EXTRA_ID))
        assertTrue(relay.getBooleanExtra(Nip55.EXTRA_REJECTED, false))
        assertFalse(relay.hasExtra(Nip55.EXTRA_AGGREGATE_RESULT))
        assertEquals("real-relay-id", relay.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        assertFalse(relay.getBooleanExtra(AmberSignerRelay.EXTRA_LAUNCH_FAILED, true))
        assertEquals(SIGNER_A, relay.getStringExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE))
        assertFalse(relay.hasExtra("untrusted_string"))
        assertFalse(relay.hasExtra("untrusted_parcelable"))

        val direct = AmberSignerRelay.buildDirectResultIntent("direct-id", raw, signerPackage = SIGNER_A)
        assertEquals("res", direct.getStringExtra(Nip55.EXTRA_RESULT))
        assertEquals("direct-id", direct.getStringExtra(Nip55.EXTRA_ID))
        assertEquals(SIGNER_A, direct.getStringExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE))
        assertFalse(direct.hasExtra(Nip55.EXTRA_AGGREGATE_RESULT))
        assertFalse(direct.hasExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        assertFalse(direct.hasExtra(AmberSignerRelay.EXTRA_LAUNCH_FAILED))
        assertFalse(direct.hasExtra("untrusted_string"))
        assertFalse(direct.hasExtra("untrusted_parcelable"))

        val appAggregate =
            AmberAggregateResult(
                id = "agg-id",
                result = "res",
                event = null,
                signature = "sig",
                packageName = SIGNER_A,
                rejected = false,
            ).toIntent(SIGNER_A)
        assertTrue(appAggregate.getBooleanExtra(Nip55.EXTRA_AGGREGATE_RESULT, false))
        assertEquals(SIGNER_A, appAggregate.getStringExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE))
    }

    @Test
    fun relayBuildersDropUnloadableParcelablesWhileKeepingAppCorrelation() {
        val poisoned = parcelled(Intent().putExtra(Nip55.EXTRA_RESULT, "res").putExtra("boom", Unloadable()))
        val safeRelay = AmberSignerRelay.buildResultIntent("safe-id", poisoned, handledSignerPackage = SIGNER_A)
        assertEquals("safe-id", safeRelay.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        assertNull(safeRelay.getStringExtra(Nip55.EXTRA_RESULT))
        val safeDirect = AmberSignerRelay.buildDirectResultIntent("safe-direct", poisoned, signerPackage = SIGNER_A)
        assertEquals("safe-direct", safeDirect.getStringExtra(Nip55.EXTRA_ID))
        assertNull(safeDirect.getStringExtra(Nip55.EXTRA_RESULT))
    }

    @Test
    fun untrustedParcelablesAreDroppedInChoiceReceiverAndCoordinator() {
        val requestId = "poisoned-choice"
        AmberSignerRelay.registerHandledSignerRequest(requestId)
        val poisonedChoice =
            parcelled(
                Intent()
                    .putExtra(AmberSignerRelay.EXTRA_CHOOSER_REQUEST_ID, requestId)
                    .putExtra(Intent.EXTRA_CHOSEN_COMPONENT, ComponentName(SIGNER_A, "SignerActivity"))
                    .putExtra("boom", Unloadable()),
            )
        AmberSignerChoiceReceiver().onReceive(context, poisonedChoice)
        assertNull(AmberSignerRelay.consumeHandledSignerPackage(requestId))

        pinGroupedAmber(accounts = arrayOf(ACCOUNT_A))
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcome.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("poisoned-grouped", currentUser = ACCOUNT_A),
                    timeoutMs = 5_000,
                    requestId = "poisoned-grouped",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()
        awaitLaunchCount(1)

        val poisonedResult =
            parcelled(
                Intent()
                    .putExtra(Nip55.EXTRA_ID, "poisoned-grouped")
                    .putExtra(Nip55.EXTRA_RESULT, "ok")
                    .putExtra("boom", Unloadable()),
            )
        AmberActivityCoordinator.deliverResult(resultOk = true, data = poisonedResult)
        assertTrue(done.await(2, TimeUnit.SECONDS))
        val completed = outcome.get() as AmberActivityCoordinator.Outcome.Completed
        assertFalse(completed.resultOk)
        assertNull(completed.data)
    }

    @Test
    fun untrustedParcelablesInDictationProviderResultCancelWithoutCrashing() {
        val harness = ConversationDictationControllerHarness()
        val key = ConversationDictationControllerHarness.key()
        val fixture =
            harness.fixture(
                draft = TextFieldValue("Hello ", TextRange(6)),
                platform = ConversationDictationControllerHarness.FakePlatform(hasPermission = false),
            )
        val startProvider = {
            assertTrue(
                fixture.controller.requestProviderActivityStart(
                    ConversationDictationControllerHarness.ACCOUNT,
                    ConversationDictationControllerHarness.GROUP,
                    fixture.drafts.getValue(key),
                ),
            )
            val id = fixture.controller.providerActivityRequestId
            assertTrue(fixture.controller.beginProviderActivityLaunch(id))
            id
        }

        val poisonedReq = startProvider()
        val poisonedDictation =
            parcelled(
                Intent()
                    .putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("spoken"))
                    .putExtra("boom", Unloadable()),
            )
        deliverDictationProviderActivityResult(fixture.controller, Activity.RESULT_OK, poisonedDictation, poisonedReq)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals("Hello ", fixture.drafts.getValue(key).text)

        val nullDataReq = startProvider()
        deliverDictationProviderActivityResult(fixture.controller, Activity.RESULT_OK, null, nullDataReq)
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.NoSpeech, failed.reason)
        fixture.controller.dismissFailure()

        val okReq = startProvider()
        val validDictation =
            parcelled(Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("spoken")))
        deliverDictationProviderActivityResult(fixture.controller, Activity.RESULT_OK, validDictation, okReq)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals("Hello spoken", fixture.drafts.getValue(key).text)
    }

    @Test
    fun sourceGuardsPreventPrematurePersistenceBulkPutExtrasAndUncheckedExternalIntents() {
        val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberSignerController.kt")
        assertFalse(
            "parsePublicKey must not persist signer binding",
            "saveSignerPackage(" in controller.functionBody("parsePublicKey"),
        )

        val relay = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberSignerRelay.kt")
        assertFalse(
            "buildResultIntent must not bulk copy extras",
            "putExtras(" in relay.functionBody("buildResultIntent"),
        )
        assertFalse(
            "buildDirectResultIntent must not bulk copy extras",
            "putExtras(" in relay.functionBody("buildDirectResultIntent"),
        )
        assertTrue("copyAllowlistedSignerExtras(" in relay.functionBody("buildResultIntent"))
        assertTrue("copyAllowlistedSignerExtras(" in relay.functionBody("buildDirectResultIntent"))

        val receiver = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberSignerChoiceReceiver.kt")
        assertTrue("readableInboundIntent(" in receiver.functionBody("onReceive"))

        val relayActivity =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberSignerRelayActivity.kt")
        assertTrue("readableInboundIntent(" in relayActivity.functionBody("finishWithSignerResult"))

        val coordinator = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberActivityCoordinator.kt")
        assertTrue("readableInboundIntent(" in coordinator.functionBody("deliverResult"))

        val whiteNoiseApp = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/WhiteNoiseApp.kt")
        assertTrue("deliverDictationProviderActivityResult(" in whiteNoiseApp.functionBody("WhiteNoiseApp"))
        val dictationResult =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/ConversationDictationActivityResult.kt")
        assertTrue("readableInboundIntent(" in dictationResult.functionBody("deliverDictationProviderActivityResult"))

        val signer = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberExternalSigner.kt")
        val resolveBody = signer.functionBody("resolveVerifiedSignerPackage")
        assertTrue("Nip55.savedSignerPackage(appContext, accountPubkey)" in resolveBody)
        assertTrue("Nip55.verifySignerCertificate(appContext, accountPubkey, packageName)" in resolveBody)
    }

    @Test
    fun pinnedPublicKeyRequestTargetsPinnedSignerDirectlyAndRefusesCertificateMismatch() {
        context.installSigner(SIGNER_A, AMBER_CERT)
        context.installSigner(SIGNER_B, OTHER_CERT)
        registerSignerHandler(Nip55.buildGetPublicKeyIntent("probe-a"), SIGNER_A, "$SIGNER_A.SignerActivity")
        registerSignerHandler(Nip55.buildGetPublicKeyIntent("probe-b"), SIGNER_B, "$SIGNER_B.SignerActivity")
        val expectedPin = checkNotNull(Nip55.readSignerCertificatePin(context, SIGNER_A))

        val result = AtomicReference<AmberPublicKeyResult>()
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                result.set(
                    AmberSignerController(context, approvalTimeoutMs = 5_000)
                        .requestPublicKey(targetSignerPackage = SIGNER_A, expectedCertificatePin = expectedPin),
                )
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                done.countDown()
            }
        }.start()

        val relayLaunch = awaitRelayLaunch()
        val requestId = checkNotNull(relayLaunch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))

        @Suppress("DEPRECATION")
        val signerIntent = checkNotNull(relayLaunch.getParcelableExtra<Intent>(AmberSignerRelay.EXTRA_SIGNER_INTENT))
        assertEquals(SIGNER_A, signerIntent.`package`)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                AmberSignerRelay.buildResultIntent(
                    requestId,
                    Intent().putExtra(Nip55.EXTRA_RESULT, ACCOUNT_A).putExtra(Nip55.EXTRA_PACKAGE, SIGNER_A),
                    handledSignerPackage = SIGNER_A,
                ),
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        failure.get()?.let { throw it }
        assertEquals(AmberPublicKeyResult(ACCOUNT_A, SIGNER_A), result.get())

        // Re-signing the pinned signer package with a different certificate must refuse launch before opening UI.
        launches.clear()
        context.installSigner(SIGNER_A, OTHER_CERT)
        val mismatch =
            runCatching {
                AmberSignerController(context, approvalTimeoutMs = 5_000)
                    .requestPublicKey(targetSignerPackage = SIGNER_A, expectedCertificatePin = expectedPin)
            }.exceptionOrNull()
        assertTrue(mismatch is MarmotKitException.Runtime)
        assertTrue(launches.isEmpty())
    }

    @Test
    fun amberLockGateAndSetupReconnectPinPreservationGuardsStayWired() {
        val mainActivity = appModuleSource("src/main/java/dev/ipf/whitenoise/android/MainActivity.kt")
        val registerBody = mainActivity.functionBody("registerAmberSignerLauncher")
        assertTrue("registerGatedAmberLauncher(appState.appLock)" in registerBody)
        val launcher = appModuleSource("src/main/java/dev/ipf/whitenoise/android/MainActivityAmberLauncher.kt")
        val launcherBody = launcher.functionBody("registerGatedAmberLauncher")
        assertTrue("lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)" in launcherBody)
        assertTrue("appLock.foregroundWorkAllowed" in launcherBody)

        val coordinator = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberActivityCoordinator.kt")
        assertTrue("activeInteractiveHost()" in coordinator.functionBody("awaitApproval"))
        assertTrue("activeInteractiveHost()" in coordinator.functionBody("awaitSerializedApproval"))
        assertTrue("activeInteractiveHost()" in coordinator.functionBody("awaitGroupedSlot"))
        assertTrue("activeInteractiveHost()" in coordinator.functionBody("attemptGroupedLaunch"))

        val externalSigners =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateExternalSigners.kt")
        assertTrue(
            "unpinned setup reconnect must verify a fresh challenge before persisting the binding",
            "verifyAndCommitUnpinnedAmberBinding(" in externalSigners.functionBody("reconnectAmberSetupSigner"),
        )
        val verifyBody = externalSigners.functionBody("verifyAndCommitUnpinnedAmberBinding")
        assertTrue("AmberReconnectChallenge.create(" in verifyBody)
        assertTrue("challenge.verifySignedEvent(" in verifyBody)
        assertTrue("commitVerifiedAmberPin(" in verifyBody)
        val challenge = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberReconnectChallenge.kt")
        assertTrue("NostrEventVerifier::verifies" in challenge)
        val signer = appModuleSource("src/main/java/dev/ipf/whitenoise/android/amber/AmberExternalSigner.kt")
        assertFalse("markSignedEvent(" in signer)
    }

    private fun parcelled(intent: Intent): Intent {
        val parcel = Parcel.obtain()
        return try {
            intent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel).apply {
                setExtrasClassLoader(Unloadable::class.java.classLoader)
            }
        } finally {
            parcel.recycle()
        }
    }

    private class Unloadable : Parcelable {
        override fun describeContents() = 0

        override fun writeToParcel(
            dest: Parcel,
            flags: Int,
        ) = dest.writeInt(1)

        companion object CREATOR : Parcelable.Creator<Unloadable> {
            override fun createFromParcel(source: Parcel): Unloadable = throw BadParcelableException(MISSING_CLASS)

            private const val MISSING_CLASS = "ClassNotFoundException when unmarshalling"

            override fun newArray(size: Int): Array<Unloadable?> = arrayOfNulls(size)
        }
    }

    private class StaticResultProvider(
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

    private companion object {
        const val ACCOUNT_A = "aa000000000000000000000000000000000000000000000000000000000000aa"
        const val ACCOUNT_B = "bb000000000000000000000000000000000000000000000000000000000000bb"
        const val SIGNER_A = "com.example.signer.alpha"
        const val SIGNER_B = "com.example.signer.beta"
        val OTHER_CERT = byteArrayOf(9, 8, 7)
    }
}
