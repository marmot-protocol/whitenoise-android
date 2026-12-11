package dev.ipf.whitenoise.android.amber

import android.content.ComponentName
import android.content.Intent
import android.os.Parcel
import android.service.chooser.ChooserResult
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Pins request-id correlation for Amber signer prompts: late results from a
 * prior, timed-out prompt must not satisfy the next caller, while the current
 * prompt's cancellation (signer data null) must complete promptly via the relay.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Relay and grouped prompt lifecycle scenarios share one process-wide coordinator fixture.
class AmberActivityCoordinatorTest : AmberCoordinatorTestBase() {
    @Test
    fun staleResultCannotSatisfyGetPublicKey() {
        assertFalse(
            AmberActivityCoordinator.shouldAcceptResult(
                expectedId = "login-req-7f3a",
                resultId = "stale-sign-event-id",
            ),
        )
    }

    @Test
    fun matchingRequestIdsAreAccepted() {
        assertTrue(AmberActivityCoordinator.shouldAcceptResult(expectedId = "req-A", resultId = "req-A"))
    }

    @Test
    fun resultWithoutRelayRequestIdIsDropped() {
        assertFalse(AmberActivityCoordinator.shouldAcceptResult(expectedId = "req-A", resultId = null))
    }

    @Test
    fun getPublicKeyIntentCarriesCompleteTypedGrantSetAndLaunchContract() {
        val requestId = "login-req-7f3a"
        val intent = Nip55.buildGetPublicKeyIntent(requestId)

        assertSignerFacingLoginIntent(intent, requestId)
    }

    @Test
    fun relayCancellationCarriesTrustedRequestId() {
        val requestId = "current-get-public-key"
        val signerData =
            Intent().apply {
                putExtra(AmberSignerRelay.EXTRA_REQUEST_ID, "signer-controlled-id")
                putExtra(AmberSignerRelay.EXTRA_LAUNCH_FAILED, true)
                putExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE, "com.spoofed.signer")
                putExtra(Nip55.EXTRA_RESULT, "npub1result")
            }

        val result =
            AmberSignerRelay.buildResultIntent(
                requestId,
                signerData,
                handledSignerPackage = "com.actual.signer",
            )
        val nullDataResult = AmberSignerRelay.buildResultIntent(requestId, signerData = null)

        assertEquals(requestId, result.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        assertFalse(result.getBooleanExtra(AmberSignerRelay.EXTRA_LAUNCH_FAILED, false))
        assertEquals("com.actual.signer", result.getStringExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE))
        assertEquals("npub1result", result.getStringExtra(Nip55.EXTRA_RESULT))
        assertEquals(requestId, nullDataResult.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
    }

    @Test
    fun soleResolvedSignerIsMadeExplicitAndRecordedAsHandled() {
        val requestId = "single-signer"
        val signerIntent = Nip55.buildGetPublicKeyIntent(requestId)
        registerSignerHandler(signerIntent, "com.example.signer", "com.example.signer.SignerActivity")

        val prepared = AmberSignerRelay.prepareSignerLaunch(context, requestId, signerIntent)

        assertEquals(
            ComponentName("com.example.signer", "com.example.signer.SignerActivity"),
            prepared?.component,
        )
        assertSignerFacingLoginIntent(checkNotNull(prepared), requestId)
        assertEquals("com.example.signer", AmberSignerRelay.consumeHandledSignerPackage(requestId))
    }

    @Test
    fun chooserTargetPreservesCompleteLoginPermissions() {
        val requestId = "multiple-signers"
        val signerIntent = Nip55.buildGetPublicKeyIntent(requestId)
        registerSignerHandler(signerIntent, "com.example.first", "com.example.first.SignerActivity")
        registerSignerHandler(signerIntent, "com.example.second", "com.example.second.SignerActivity")

        val chooser = checkNotNull(AmberSignerRelay.prepareSignerLaunch(context, requestId, signerIntent))
        val target = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))

        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertSignerFacingLoginIntent(target, requestId)
        AmberSignerRelay.consumeHandledSignerPackage(requestId)
    }

    @Test
    fun relayParcelBoundaryPreservesCompleteLoginPermissions() {
        val requestId = "parcelled-login"
        val relayIntent = AmberSignerRelay.buildLaunchIntent(requestId, Nip55.buildGetPublicKeyIntent(requestId))
        val parcel = Parcel.obtain()
        val restored =
            try {
                relayIntent.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                Intent.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        val restoredSignerIntent =
            checkNotNull(restored.getParcelableExtra(AmberSignerRelay.EXTRA_SIGNER_INTENT, Intent::class.java))

        assertEquals(requestId, restored.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        assertSignerFacingLoginIntent(restoredSignerIntent, requestId)
    }

    @Test
    fun chooserCallbackRecordsThePackageSelectedByAndroid() {
        val requestId = "chosen-signer"
        AmberSignerRelay.registerHandledSignerRequest(requestId)
        AmberSignerChoiceReceiver().onReceive(
            context,
            Intent().apply {
                putExtra(AmberSignerRelay.EXTRA_CHOOSER_REQUEST_ID, requestId)
                putExtra(Intent.EXTRA_CHOSEN_COMPONENT, ComponentName("com.chosen.signer", "SignerActivity"))
            },
        )

        assertEquals("com.chosen.signer", AmberSignerRelay.consumeHandledSignerPackage(requestId))
    }

    @Test
    fun chooserResultRecordsThePackageSelectedByAndroidOnApi35AndLater() {
        val requestId = "chosen-signer-result"
        AmberSignerRelay.registerHandledSignerRequest(requestId)
        val component = ComponentName("com.modern.signer", "SignerActivity")
        val chooserResult =
            ChooserResult::class.java
                .getDeclaredConstructor(
                    Int::class.javaPrimitiveType,
                    ComponentName::class.java,
                    Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }
                .newInstance(ChooserResult.CHOOSER_RESULT_SELECTED_COMPONENT, component, false)
        AmberSignerChoiceReceiver().onReceive(
            context,
            Intent().apply {
                putExtra(AmberSignerRelay.EXTRA_CHOOSER_REQUEST_ID, requestId)
                putExtra(Intent.EXTRA_CHOOSER_RESULT, chooserResult)
            },
        )

        assertEquals("com.modern.signer", AmberSignerRelay.consumeHandledSignerPackage(requestId))
    }

    @Test
    fun successfulSignerResultWaitsForTheChooserCallbackPackage() =
        runBlocking {
            val requestId = "fast-signer-before-chooser-callback"
            AmberSignerRelay.registerHandledSignerRequest(requestId)
            val handledPackage =
                async(start = CoroutineStart.UNDISPATCHED) {
                    AmberSignerRelay.awaitHandledSignerPackage(requestId, timeoutMs = 2_000)
                }

            assertFalse(handledPackage.isCompleted)
            AmberSignerChoiceReceiver().onReceive(
                context,
                Intent().apply {
                    putExtra(AmberSignerRelay.EXTRA_CHOOSER_REQUEST_ID, requestId)
                    putExtra(Intent.EXTRA_CHOSEN_COMPONENT, ComponentName("com.fast.signer", "SignerActivity"))
                },
            )

            assertEquals("com.fast.signer", handledPackage.await())
            assertEquals("com.fast.signer", AmberSignerRelay.consumeHandledSignerPackage(requestId))
            assertNull(AmberSignerRelay.consumeHandledSignerPackage(requestId))
        }

    @Test
    fun publicKeyLoginReturnsTheResolvedPackageWithoutPrematurePersistence() {
        val signerPackage = "com.example.signer"
        context.installSigner(signerPackage, AMBER_CERT)
        val signerIntent = Nip55.buildGetPublicKeyIntent("probe")
        registerSignerHandler(signerIntent, signerPackage, "$signerPackage.SignerActivity")
        val result = AtomicReference<AmberPublicKeyResult>()
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                result.set(AmberSignerController(context, approvalTimeoutMs = 5_000).requestPublicKey())
            } catch (throwable: Throwable) {
                failure.set(throwable)
            } finally {
                done.countDown()
            }
        }.start()

        val relayLaunch = awaitRelayLaunch()
        val requestId = checkNotNull(relayLaunch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        val launchedSignerIntent =
            checkNotNull(relayLaunch.getParcelableExtra(AmberSignerRelay.EXTRA_SIGNER_INTENT, Intent::class.java))
        assertNotNull(AmberSignerRelay.prepareSignerLaunch(context, requestId, launchedSignerIntent))
        val handledPackage = AmberSignerRelay.consumeHandledSignerPackage(requestId)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                AmberSignerRelay.buildResultIntent(
                    requestId,
                    Intent().apply {
                        putExtra(Nip55.EXTRA_RESULT, "npub1resolved")
                        putExtra(Nip55.EXTRA_PACKAGE, signerPackage)
                    },
                    handledSignerPackage = handledPackage,
                ),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        failure.get()?.let { throw it }
        assertEquals(AmberPublicKeyResult("npub1resolved", signerPackage), result.get())
        assertNull(Nip55.savedSignerPackage(context, "npub1resolved"))
    }

    @Test
    fun publicKeyLoginUsesDirectGroupedPathForSoleAmber64() {
        installAmber("6.4.0")
        val probe = Nip55.buildGetPublicKeyIntent("probe")
        registerSignerHandler(probe, Nip55.AMBER_PACKAGE, "${Nip55.AMBER_PACKAGE}.SignerActivity")
        val pubkey = "ab".repeat(32)
        val result = AtomicReference<AmberPublicKeyResult>()
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                result.set(AmberSignerController(context, approvalTimeoutMs = 5_000).requestPublicKey())
            } catch (throwable: Throwable) {
                failure.set(throwable)
            } finally {
                done.countDown()
            }
        }.start()

        val signerLaunch = awaitRelayLaunch()
        assertEquals(Nip55.AMBER_PACKAGE, signerLaunch.`package`)
        assertFalse(signerLaunch.component?.className == AmberSignerRelayActivity::class.java.name)
        val requestId = checkNotNull(signerLaunch.getStringExtra(Nip55.EXTRA_ID))
        assertSignerFacingLoginIntent(signerLaunch, requestId)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                Intent()
                    .putExtra(Nip55.EXTRA_ID, requestId)
                    .putExtra(Nip55.EXTRA_RESULT, pubkey)
                    .putExtra(Nip55.EXTRA_PACKAGE, Nip55.AMBER_PACKAGE),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        failure.get()?.let { throw it }
        assertEquals(AmberPublicKeyResult(pubkey, Nip55.AMBER_PACKAGE), result.get())
        assertNull(Nip55.savedSignerPackage(context, pubkey))
    }

    @Test
    fun directGroupedLoginRejectsASpoofedSignerPackageEcho() {
        installAmber("6.4.0")
        val probe = Nip55.buildGetPublicKeyIntent("probe")
        registerSignerHandler(probe, Nip55.AMBER_PACKAGE, "${Nip55.AMBER_PACKAGE}.SignerActivity")
        val pubkey = "ab".repeat(32)
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                AmberSignerController(context, approvalTimeoutMs = 5_000).requestPublicKey()
            } catch (throwable: Throwable) {
                failure.set(throwable)
            } finally {
                done.countDown()
            }
        }.start()

        val signerLaunch = awaitRelayLaunch()
        val requestId = checkNotNull(signerLaunch.getStringExtra(Nip55.EXTRA_ID))
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                Intent()
                    .putExtra(Nip55.EXTRA_ID, requestId)
                    .putExtra(Nip55.EXTRA_RESULT, pubkey)
                    .putExtra(Nip55.EXTRA_PACKAGE, "com.example.spoofed"),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue(failure.get() is MarmotKitException.Runtime)
        assertNull(Nip55.savedSignerPackage(context, pubkey))
    }

    @Test
    fun publicKeyLoginKeepsSerializedChooserWhenSignerChoiceIsAmbiguous() {
        installAmber("6.4.0")
        val probe = Nip55.buildGetPublicKeyIntent("probe")
        registerSignerHandler(probe, Nip55.AMBER_PACKAGE, "${Nip55.AMBER_PACKAGE}.SignerActivity")
        registerSignerHandler(probe, "com.example.other", "com.example.other.SignerActivity")
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                AmberSignerController(context, approvalTimeoutMs = 5_000).requestPublicKey()
            } catch (throwable: Throwable) {
                failure.set(throwable)
            } finally {
                done.countDown()
            }
        }.start()

        val relayLaunch = awaitRelayLaunch()
        assertEquals(AmberSignerRelayActivity::class.java.name, relayLaunch.component?.className)
        val requestId = checkNotNull(relayLaunch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        val signerIntent =
            checkNotNull(relayLaunch.getParcelableExtra(AmberSignerRelay.EXTRA_SIGNER_INTENT, Intent::class.java))
        assertEquals(
            Intent.ACTION_CHOOSER,
            AmberSignerRelay.prepareSignerLaunch(context, requestId, signerIntent)?.action,
        )
        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data = AmberSignerRelay.buildResultIntent(requestId, signerData = null),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue(failure.get() is MarmotKitException.ExternalSignerRejected)
        assertNull(Nip55.savedSignerPackage(context, "account-a"))
    }

    @Test
    fun publicKeyLoginKeepsSerializedRelayForOlderAmber() {
        installAmber("6.2.9")
        val probe = Nip55.buildGetPublicKeyIntent("probe")
        registerSignerHandler(probe, Nip55.AMBER_PACKAGE, "${Nip55.AMBER_PACKAGE}.SignerActivity")
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                AmberSignerController(context, approvalTimeoutMs = 5_000).requestPublicKey()
            } catch (throwable: Throwable) {
                failure.set(throwable)
            } finally {
                done.countDown()
            }
        }.start()

        val relayLaunch = awaitRelayLaunch()
        assertEquals(AmberSignerRelayActivity::class.java.name, relayLaunch.component?.className)
        val requestId = checkNotNull(relayLaunch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data = AmberSignerRelay.buildResultIntent(requestId, signerData = null),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue(failure.get() is MarmotKitException.ExternalSignerRejected)
        assertNull(Nip55.savedSignerPackage(context, "account-a"))
    }

    @Test
    fun getPublicKeyCancellationCompletesPromptly() {
        val requestId = "current-get-public-key"

        val outcomeRef = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        val worker =
            Thread {
                outcomeRef.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildGetPublicKeyIntent(requestId),
                        timeoutMs = 5_000,
                        requestId = requestId,
                    ),
                )
                done.countDown()
            }
        worker.start()

        val relayLaunch = awaitRelayLaunch()
        assertEquals(AmberSignerRelayActivity::class.java.name, relayLaunch.component?.className)
        assertEquals(requestId, relayLaunch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
        val signerIntent = relayLaunch.getParcelableExtra(AmberSignerRelay.EXTRA_SIGNER_INTENT, Intent::class.java)
        assertEquals(requestId, signerIntent?.getStringExtra(Nip55.EXTRA_ID))

        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data =
                Intent().apply {
                    putExtra(AmberSignerRelay.EXTRA_REQUEST_ID, requestId)
                },
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        val outcome = outcomeRef.get()
        assertTrue(outcome is AmberActivityCoordinator.Outcome.Completed)
        outcome as AmberActivityCoordinator.Outcome.Completed
        assertFalse(outcome.resultOk)
        assertEquals(requestId, outcome.data?.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
    }

    @Test
    fun relayLaunchFailureReturnsUnavailable() {
        val requestId = "signer-vanished"
        val outcomeRef = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcomeRef.set(
                AmberActivityCoordinator.awaitApproval(
                    Nip55.buildGetPublicKeyIntent(requestId),
                    timeoutMs = 5_000,
                    requestId = requestId,
                ),
            )
            done.countDown()
        }.start()

        awaitRelayLaunch()
        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data =
                Intent().apply {
                    putExtra(AmberSignerRelay.EXTRA_REQUEST_ID, requestId)
                    putExtra(AmberSignerRelay.EXTRA_LAUNCH_FAILED, true)
                },
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, outcomeRef.get())
    }

    @Test
    fun staleCancellationAfterTimeoutDoesNotSatisfyNextRequest() {
        val staleRequestId = "stale-get-public-key"
        val currentRequestId = "current-get-public-key"

        val firstOutcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val firstDone = CountDownLatch(1)
        val firstWorker =
            Thread {
                firstOutcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildGetPublicKeyIntent(staleRequestId),
                        timeoutMs = STALE_REQUEST_TIMEOUT_MS,
                        requestId = staleRequestId,
                    ),
                )
                firstDone.countDown()
            }
        firstWorker.start()
        awaitRelayLaunch()

        assertTrue(firstDone.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.TimedOut, firstOutcome.get())

        launched.set(null)
        val secondOutcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val secondDone = CountDownLatch(1)
        val secondWorker =
            Thread {
                secondOutcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildGetPublicKeyIntent(currentRequestId),
                        timeoutMs = 5_000,
                        requestId = currentRequestId,
                    ),
                )
                secondDone.countDown()
            }
        secondWorker.start()
        awaitRelayLaunch()

        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data =
                Intent().apply {
                    putExtra(AmberSignerRelay.EXTRA_REQUEST_ID, staleRequestId)
                },
        )

        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data =
                Intent().apply {
                    putExtra(AmberSignerRelay.EXTRA_REQUEST_ID, currentRequestId)
                },
        )

        assertTrue(secondDone.await(2, TimeUnit.SECONDS))

        val outcome = secondOutcome.get()
        assertTrue(outcome is AmberActivityCoordinator.Outcome.Completed)
        outcome as AmberActivityCoordinator.Outcome.Completed
        assertFalse(outcome.resultOk)
        assertEquals(currentRequestId, outcome.data?.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
    }

    @Test
    fun nip55RejectionCompletesPromptly() {
        val requestId = "current-sign-event"
        val packageName = "com.example.signer"
        val eventJson = """{"kind":1,"content":"hello"}"""

        val outcomeRef = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        val worker =
            Thread {
                outcomeRef.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildSignEventIntent(packageName, eventJson, requestId, currentUser = "abc"),
                        timeoutMs = 5_000,
                        requestId = requestId,
                    ),
                )
                done.countDown()
            }
        worker.start()

        awaitRelayLaunch()
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                AmberSignerRelay.buildResultIntent(
                    requestId,
                    signerData = Intent().apply { putExtra(Nip55.EXTRA_REJECTED, true) },
                ),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        val outcome = outcomeRef.get()
        assertTrue(outcome is AmberActivityCoordinator.Outcome.Completed)
        outcome as AmberActivityCoordinator.Outcome.Completed
        assertTrue(outcome.resultOk)
        assertTrue(readRejectedIntentExtra(outcome.data))
        assertEquals(requestId, outcome.data?.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
    }

    @Test
    @Suppress("LongMethod") // Duplicate, unknown, and missing IDs must remain one exact-once correlation scenario.
    fun duplicateUnknownAndMissingAggregateIdsCannotCompletePendingRequests() {
        pinGroupedAmber()
        val firstId = "grouped-first"
        val secondId = "grouped-second"
        val first = AtomicReference<AmberActivityCoordinator.Outcome>()
        val second = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(2)

        listOf(firstId to first, secondId to second).forEach { (id, destination) ->
            Thread {
                destination.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildCryptoIntent(
                            SignerOp.Nip44Decrypt,
                            Nip55.AMBER_PACKAGE,
                            content = "payload-$id",
                            counterparty = "counterparty",
                            currentUser = "account-a",
                            id = id,
                        ),
                        timeoutMs = 5_000,
                        requestId = id,
                        allowGrouping = true,
                    ),
                )
                done.countDown()
            }.start()
        }
        awaitLaunchCount(2)

        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                Intent().putExtra(
                    Nip55.EXTRA_RESULTS,
                    """
                    [
                        {"id":"$firstId","result":"first-value"},
                        {"id":"unknown","result":"unknown-value"},
                        {"id":"$firstId","result":"duplicate-value"}
                    ]
                    """.trimIndent(),
                ),
        )
        assertEquals("malformed aggregates complete nothing", 2, AmberActivityCoordinator.groupedPendingCountForTest())
        assertNull(first.get())
        assertNull(second.get())

        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, firstId).putExtra(Nip55.EXTRA_RESULT, "first-safe"),
        )
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, secondId).putExtra(Nip55.EXTRA_RESULT, "second-safe"),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(
            "first-safe",
            (first.get() as AmberActivityCoordinator.Outcome.Completed).data?.getStringExtra(Nip55.EXTRA_RESULT),
        )
        assertEquals(
            "second-safe",
            (second.get() as AmberActivityCoordinator.Outcome.Completed).data?.getStringExtra(Nip55.EXTRA_RESULT),
        )
    }

    @Test
    fun staleNip55RejectionAfterTimeoutDoesNotSatisfyNextRequest() {
        val staleRequestId = "stale-sign-event"
        val currentRequestId = "current-sign-event"
        val packageName = "com.example.signer"
        val eventJson = """{"kind":1,"content":"hello"}"""

        val firstOutcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val firstDone = CountDownLatch(1)
        val firstWorker =
            Thread {
                firstOutcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildSignEventIntent(packageName, eventJson, staleRequestId, currentUser = "abc"),
                        timeoutMs = STALE_REQUEST_TIMEOUT_MS,
                        requestId = staleRequestId,
                    ),
                )
                firstDone.countDown()
            }
        firstWorker.start()
        awaitRelayLaunch()

        assertTrue(firstDone.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.TimedOut, firstOutcome.get())

        launched.set(null)
        val secondOutcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val secondDone = CountDownLatch(1)
        val secondWorker =
            Thread {
                secondOutcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildSignEventIntent(packageName, eventJson, currentRequestId, currentUser = "abc"),
                        timeoutMs = 5_000,
                        requestId = currentRequestId,
                    ),
                )
                secondDone.countDown()
            }
        secondWorker.start()
        awaitRelayLaunch()

        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                AmberSignerRelay.buildResultIntent(
                    staleRequestId,
                    signerData = Intent().apply { putExtra(Nip55.EXTRA_REJECTED, true) },
                ),
        )

        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                AmberSignerRelay.buildResultIntent(
                    currentRequestId,
                    signerData = Intent().apply { putExtra(Nip55.EXTRA_REJECTED, true) },
                ),
        )

        assertTrue(secondDone.await(2, TimeUnit.SECONDS))

        val outcome = secondOutcome.get()
        assertTrue(outcome is AmberActivityCoordinator.Outcome.Completed)
        outcome as AmberActivityCoordinator.Outcome.Completed
        assertTrue(outcome.resultOk)
        assertEquals(currentRequestId, outcome.data?.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))
    }
}

/**
 * The stale request must reach its launch before its real-time deadline lapses, or the launch is skipped and no relay
 * request exists to go stale. 100 ms lost that race on a loaded machine.
 */
private const val STALE_REQUEST_TIMEOUT_MS = 500L
