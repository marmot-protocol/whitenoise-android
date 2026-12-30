package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.marmotkit.Nip46SessionFfi
import dev.ipf.marmotkit.Nip46StateFfi
import dev.ipf.marmotkit.Nip46StatusFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingOptionsFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.marmotkit.OnboardingSubscription
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerFailure
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.remoteSignerFailureFor
import dev.ipf.whitenoise.android.ui.onboarding.setup.AccountSetupController
import dev.ipf.whitenoise.android.ui.onboarding.setup.SetupRequest
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupOptions
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

private const val RECEIVER_TIMEOUT_MS = 100L
private const val EXISTING_LABEL = "existing"
private const val REMOTE_LABEL = "remote-signer"
private val EXISTING_HEX = "aa".repeat(32)
private val REMOTE_HEX = "cc".repeat(32)

/** Exercises NIP-46 interactive onboarding handoff, legacy fallback, staleness guards, reconnect, and teardown. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemoteSignerOnboardingTest {
    /** Clears shared preferences between test cases so remembered remote signers do not leak. */
    @After
    fun clearRemoteSignerPrefs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** First-run remote-signer login adopts the session into MDK's interactive onboarding and advances to Ready. */
    @Test
    fun firstRunRemoteSignerStartsInteractiveOnboardingAndAdvancesToReady() =
        runBlocking {
            val fixture = Fixture(firstRun = true)
            val session = allocateSession()
            val mainThread = Looper.getMainLooper().thread
            val beginOffMain = AtomicBoolean(false)
            fixture.onBeginNip46Onboarding = { passedSession, options ->
                beginOffMain.set(Thread.currentThread() !== mainThread)
                assertSame(session, passedSession)
                assertEquals(setupOptions(), options)
                fixture.pending
            }
            try {
                runWithMainLooperPumping { fixture.state.loginWithRemoteSigner(session, fixture.marmot) }

                assertTrue("beginNip46Onboarding must run off the main thread", beginOffMain.get())
                assertTrue(fixture.calls.contains("beginNip46Onboarding"))
                assertFalse(
                    "interactive onboarding must not call legacy nip46Login",
                    fixture.calls.contains("nip46Login"),
                )
                assertTrue(REMOTE_HEX in fixture.state.rememberedRemoteSignerAccounts())
                assertSame(session, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
                val remoteStatus = fixture.state.remoteSigners.status(REMOTE_HEX)
                assertEquals(RemoteSignerHealth.Paired, remoteStatus?.health)
                assertNull("unfinished setup must not activate yet", fixture.state.activeAccountRef)
                assertEquals(AppPhase.Onboarding, fixture.state.phase)

                val controller = checkNotNull(fixture.state.accountSetup.controller)
                assertEquals(REMOTE_HEX, controller.account)
                awaitControllerSettled(controller)
                assertTrue(fixture.calls.contains("runOnboarding"))
                assertFalse(fixture.calls.contains("setOnboardingDiscoveryRelays"))
                val snapshot = controller.state.value.snapshot
                assertEquals(REMOTE_HEX, snapshot?.accountIdHex)

                fixture.pending = fixture.pending.copy(ready = true, revision = 4uL)
                controller.openChats()
                runWithMainLooperPumping {
                    withTimeout(3_000) {
                        while (fixture.state.activeAccountRef != REMOTE_HEX) delay(1L)
                    }
                }
                assertEquals(REMOTE_HEX, fixture.state.activeAccountRef)
                assertEquals(AppPhase.Ready, fixture.state.phase)
                assertSame(session, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
            } finally {
                runWithMainLooperPumping { fixture.state.accountSetup.close() }
            }
            assertEquals(fixture.openedSubscriptions.get(), fixture.closedSubscriptions.get())
        }

    /** Add-profile remote-signer onboarding keeps the existing active account untouched until setup finishes. */
    @Test
    fun addProfileRemoteSignerOpensSetupWhilePreservingExistingActiveAccount() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val session = allocateSession()
            try {
                runWithMainLooperPumping { fixture.state.loginWithRemoteSigner(session, fixture.marmot) }
                val controller = checkNotNull(fixture.state.accountSetup.controller)
                awaitControllerSettled(controller)

                assertEquals(REMOTE_HEX, controller.account)
                assertEquals(EXISTING_LABEL, fixture.state.activeAccountRef)
                assertEquals(AppPhase.Ready, fixture.state.phase)
                assertFalse(fixture.calls.contains("nip46Login"))
                assertSame(session, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
            } finally {
                runWithMainLooperPumping { fixture.state.accountSetup.close() }
            }
        }

    /** Only MDK's explicit legacy refusal falls back to nip46Login; other failures preserve existing accounts. */
    @Test
    fun legacyFallbackRunsOnlyOnOnboardingActionUnavailableAndFailuresPreserveAccounts() =
        runBlocking {
            val unlinkedFixture = Fixture(firstRun = false)
            unlinkedFixture.beginNip46Failure = MarmotKitException.AccountUnlinked(REMOTE_HEX)
            val unlinkedSession = allocateSession()
            val unlinkedError =
                runCatching {
                    runWithMainLooperPumping {
                        unlinkedFixture.state.loginWithRemoteSigner(unlinkedSession, unlinkedFixture.marmot)
                    }
                }.exceptionOrNull()
            assertTrue(unlinkedError is MarmotKitException.AccountUnlinked)
            assertEquals(RemoteSignerFailure.Unlinked, remoteSignerFailureFor(checkNotNull(unlinkedError)))
            assertFalse(
                "non-legacy refusal must not fall back to nip46Login",
                unlinkedFixture.calls.contains("nip46Login"),
            )
            assertNull(unlinkedFixture.state.accountSetup.controller)
            assertNull(unlinkedFixture.state.remoteSigners.session(unlinkedFixture.marmot, REMOTE_HEX))
            assertFalse(REMOTE_HEX in unlinkedFixture.state.rememberedRemoteSignerAccounts())
            assertEquals(EXISTING_LABEL, unlinkedFixture.state.activeAccountRef)
            assertEquals(listOf(unlinkedFixture.existing), unlinkedFixture.state.accounts)

            val storageFixture = Fixture(firstRun = false)
            storageFixture.beginNip46Failure = MarmotKitException.Nip46(Nip46ErrorFfi.Storage())
            val storageError =
                runCatching {
                    runWithMainLooperPumping {
                        storageFixture.state.loginWithRemoteSigner(allocateSession(), storageFixture.marmot)
                    }
                }.exceptionOrNull()
            assertEquals(RemoteSignerFailure.NotSaved, remoteSignerFailureFor(checkNotNull(storageError)))
            assertFalse(storageFixture.calls.contains("nip46Login"))
            assertEquals(listOf(storageFixture.existing), storageFixture.state.accounts)

            val fallbackFixture = Fixture(firstRun = false)
            fallbackFixture.beginNip46Failure = MarmotKitException.OnboardingActionUnavailable()
            fallbackFixture.pending = fallbackFixture.pending.copy(ready = true)
            val fallbackSession = allocateSession()
            try {
                runWithMainLooperPumping {
                    fallbackFixture.state.loginWithRemoteSigner(fallbackSession, fallbackFixture.marmot)
                }
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(fallbackFixture.calls.contains("beginNip46Onboarding"))
                assertTrue(fallbackFixture.calls.contains("nip46Login"))
                assertSame(
                    fallbackSession,
                    fallbackFixture.state.remoteSigners.session(fallbackFixture.marmot, REMOTE_HEX),
                )
                assertEquals(REMOTE_HEX, fallbackFixture.state.activeAccountRef)
            } finally {
                runWithMainLooperPumping { fallbackFixture.state.accountSetup.close() }
            }
        }

    /** A restricted remote-signer sign-in carries the choice to staged setup and to the legacy fallback login. */
    @Test
    fun restrictedRemoteSignerCarriesTheChoiceToSetupAndLegacyLogin() =
        runBlocking {
            val staged = Fixture(firstRun = false)
            val stagedOptions = AtomicReference<OnboardingOptionsFfi?>()
            staged.onBeginNip46Onboarding = { _, options ->
                stagedOptions.set(options)
                staged.pending
            }
            val legacy = Fixture(firstRun = false)
            legacy.beginNip46Failure = MarmotKitException.OnboardingActionUnavailable()
            legacy.pending = legacy.pending.copy(ready = true)
            try {
                runWithMainLooperPumping {
                    staged.state.loginWithRemoteSigner(allocateSession(), staged.marmot, selectedRelaysOnly = true)
                }
                runWithMainLooperPumping {
                    legacy.state.loginWithRemoteSigner(allocateSession(), legacy.marmot, selectedRelaysOnly = true)
                }
                val restricted =
                    setupOptions().copy(discoveryRelays = MarmotClient.bootstrapRelays, selectedRelaysOnly = true)
                assertEquals(restricted, stagedOptions.get())
                assertEquals(true, legacy.nip46LoginArguments?.last())
                awaitControllerSettled(checkNotNull(staged.state.accountSetup.controller))
                assertTrue(staged.calls.contains("runOnboarding"))
                assertFalse(staged.calls.contains("setOnboardingDiscoveryRelays"))
            } finally {
                runWithMainLooperPumping { staged.state.accountSetup.close() }
                runWithMainLooperPumping { legacy.state.accountSetup.close() }
            }
        }

    /** A duplicate failure on the legacy fallback preserves existing local-signing accounts untouched. */
    @Test
    fun legacyFallbackFailurePreservesExistingAccountsWithoutAdoptingSession() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            fixture.beginNip46Failure = MarmotKitException.OnboardingActionUnavailable()
            fixture.nip46LoginFailure = MarmotKitException.DuplicateIdentity("existing local account")
            val session = allocateSession()

            val error =
                runCatching {
                    runWithMainLooperPumping { fixture.state.loginWithRemoteSigner(session, fixture.marmot) }
                }.exceptionOrNull()

            assertTrue(error is MarmotKitException.DuplicateIdentity)
            assertEquals(RemoteSignerFailure.SignInFailed, remoteSignerFailureFor(checkNotNull(error)))
            assertEquals(EXISTING_LABEL, fixture.state.activeAccountRef)
            assertEquals(listOf(fixture.existing), fixture.state.accounts)
            val existing = fixture.state.accounts.single()
            assertTrue(existing.localSigning)
            assertNull(fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
            assertFalse(REMOTE_HEX in fixture.state.rememberedRemoteSignerAccounts())
            assertNull(fixture.state.accountSetup.controller)
        }

    /** Replacing the active selection mid-handoff cancels setup while preserving the persisted signer handle. */
    @Test
    fun replacedSelectionDuringBeginCancelsSetupMountWithoutLosingSignerOwnership() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val session = allocateSession()
            fixture.onBeginNip46Onboarding = { _, _ ->
                fixture.state.accountSession.handoff
                    .beginRequest("replacement")
                fixture.pending
            }

            val error =
                runCatching {
                    runWithMainLooperPumping { fixture.state.loginWithRemoteSigner(session, fixture.marmot) }
                }.exceptionOrNull()

            assertTrue(error is CancellationException)
            assertNull(
                "stale handoff must not mount setup over a newer selection",
                fixture.state.accountSetup.controller,
            )
            assertTrue(
                "persisted NIP-46 account must still be remembered so it is never treated as Amber",
                REMOTE_HEX in fixture.state.rememberedRemoteSignerAccounts(),
            )
            assertSame(session, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
        }

    /** Replacing the runtime mid-handoff cancels setup and never attaches the old handle to the new runtime. */
    @Test
    fun replacedRuntimeDuringBeginCancelsSetupAndRejectsOldHandle() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val replacementRuntime = Fixture(firstRun = false).marmot
            val session = allocateSession()
            fixture.onBeginNip46Onboarding = { _, _ ->
                fixture.replaceRuntime(replacementRuntime)
                fixture.pending
            }

            val error =
                runCatching {
                    runWithMainLooperPumping { fixture.state.loginWithRemoteSigner(session, fixture.marmot) }
                }.exceptionOrNull()

            assertTrue(error is CancellationException)
            assertNull(fixture.state.accountSetup.controller)
            assertTrue(REMOTE_HEX in fixture.state.rememberedRemoteSignerAccounts())
            assertNull(
                "old runtime's session must never be adopted onto the replacement runtime",
                fixture.state.remoteSigners.session(replacementRuntime, REMOTE_HEX),
            )
        }

    /** A session whose creating runtime was already replaced cancels before any native onboarding or login call. */
    @Test
    fun replacedRuntimeBeforeBeginNeverCallsNativeOnboardingOrLogin() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val staleRuntime = fixture.marmot
            fixture.replaceRuntime(Fixture(firstRun = false).marmot)

            val error =
                runCatching {
                    runWithMainLooperPumping {
                        fixture.state.loginWithRemoteSigner(allocateSession(), staleRuntime)
                    }
                }.exceptionOrNull()

            assertTrue(error is CancellationException)
            assertTrue("stale runtime must not invoke any native call", fixture.calls.isEmpty())
            assertNull(fixture.state.accountSetup.controller)
            assertFalse(REMOTE_HEX in fixture.state.rememberedRemoteSignerAccounts())
        }

    /** Reconnecting a remembered remote signer resumes its MDK session, connects off Main, and never uses Amber. */
    @Test
    fun reconnectSetupSignerResumesRememberedRemoteSignerAndNeverFallsBackToAmber() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val mainThread = Looper.getMainLooper().thread
            val connectedOffMain = AtomicBoolean(false)
            val resumedSession =
                allocateSession().apply {
                    onConnect = {
                        connectedOffMain.set(Thread.currentThread() !== mainThread)
                        REMOTE_HEX
                    }
                }
            fixture.resumedSession.set(resumedSession)
            fixture.state.rememberRemoteSignerAccount(REMOTE_HEX, remote = true)

            var amberCalled = false
            runWithMainLooperPumping {
                fixture.state.reconnectSetupSigner(
                    runtime = fixture.marmot,
                    account = REMOTE_HEX,
                    isMountCurrent = { true },
                    requestPublicKey = { _, _ ->
                        amberCalled = true
                        error("Amber must never be called for a remote signer account")
                    },
                )
            }

            assertFalse(amberCalled)
            assertTrue(fixture.calls.contains("nip46Resume"))
            assertEquals(1, resumedSession.connectCalls)
            assertTrue("session.connect must run off the main thread", connectedOffMain.get())
            assertSame(resumedSession, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))

            // When resume cannot recover a remembered remote signer, reconnect still refuses to fall back to Amber.
            fixture.state.remoteSigners.forget(REMOTE_HEX)
            fixture.resumedSession.set(null)
            val unavailable =
                runCatching {
                    runWithMainLooperPumping {
                        fixture.state.reconnectSetupSigner(
                            runtime = fixture.marmot,
                            account = REMOTE_HEX,
                            isMountCurrent = { true },
                            requestPublicKey = { _, _ ->
                                amberCalled = true
                                error("Amber must never be called for a remote signer account")
                            },
                        )
                    }
                }.exceptionOrNull()
            assertFalse(amberCalled)
            assertTrue(unavailable is IllegalStateException)
        }

    /** Cancelling or recovering setup clears the in-memory NIP-46 handle after MDK erases local pairing credentials. */
    @Test
    fun cancelAndRecoverOnboardingDropInMemoryRemoteSignerSession() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val session = allocateSession()
            fixture.pending =
                setupSnapshot(
                    step = OnboardingStepFfi.RELAYS,
                    actions = listOf(OnboardingActionFfi.CANCEL_ONBOARDING),
                ).copy(accountIdHex = REMOTE_HEX, revision = 3uL)
            try {
                runWithMainLooperPumping { fixture.state.loginWithRemoteSigner(session, fixture.marmot) }
                val controller = checkNotNull(fixture.state.accountSetup.controller)
                awaitControllerSettled(controller)
                assertSame(session, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))

                controller.submit(SetupRequest(3uL, OnboardingStepFfi.RELAYS, OnboardingActionFfi.CANCEL_ONBOARDING))
                runWithMainLooperPumping {
                    withTimeout(3_000) {
                        while (fixture.state.accountSetup.controller != null) delay(1L)
                    }
                }
                assertTrue(fixture.calls.contains("cancelOnboarding"))
                assertNull(fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
                val cancelledStatus = fixture.state.remoteSigners.status(REMOTE_HEX)
                assertEquals(RemoteSignerHealth.PairingEnded, cancelledStatus?.health)

                // Re-adopt and verify recoverOnboarding also drops the erased session handle.
                fixture.state.remoteSigners.adopt(fixture.marmot, REMOTE_HEX, session)
                fixture.recoveryRequired = true
                assertTrue(runWithMainLooperPumping { fixture.state.accountSetup.recover(REMOTE_HEX) })
                assertTrue(fixture.calls.contains("recoverOnboarding"))
                assertNull(fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
                val recoveredStatus = fixture.state.remoteSigners.status(REMOTE_HEX)
                assertEquals(RemoteSignerHealth.PairingEnded, recoveredStatus?.health)
            } finally {
                runWithMainLooperPumping { fixture.state.accountSetup.close() }
            }
        }

    /** A local retry stays on the same account and does not repeat the remote logout. */
    @Test
    fun disconnectRetriesLocalRemovalAfterStorageFailure() =
        runBlocking {
            val fixture = Fixture(firstRun = false, persistedRemoteLabel = REMOTE_LABEL)
            val storage = Nip46ErrorFfi.Storage()
            val session = allocateSession().apply { logoutFailure = storage }
            val other = allocateSession()
            fixture.state.remoteSigners.adopt(fixture.marmot, REMOTE_HEX, session)
            fixture.state.remoteSigners.adopt(fixture.marmot, EXISTING_HEX, other)

            runWithMainLooperPumping { fixture.state.disconnectRemoteSigner(REMOTE_HEX) }
            assertEquals(
                RemoteSignerHealth.DisconnectIncomplete,
                fixture.state.remoteSigners
                    .status(REMOTE_HEX)
                    ?.health,
            )
            assertSame(session, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))

            fixture.nip46RemoveFailure = MarmotKitException.Nip46(storage)
            runWithMainLooperPumping { fixture.state.disconnectRemoteSigner(REMOTE_HEX) }
            assertEquals(
                RemoteSignerHealth.DisconnectIncomplete,
                fixture.state.remoteSigners
                    .status(REMOTE_HEX)
                    ?.health,
            )

            fixture.nip46RemoveFailure = null
            runWithMainLooperPumping { fixture.state.disconnectRemoteSigner(REMOTE_HEX) }
            assertEquals(listOf(REMOTE_LABEL, REMOTE_LABEL), fixture.removalTargets.toList())
            assertEquals(1, session.logoutCalls)
            assertEquals(
                RemoteSignerHealth.PairingEnded,
                fixture.state.remoteSigners
                    .status(REMOTE_HEX)
                    ?.health,
            )
            assertNull(fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
            assertSame(other, fixture.state.remoteSigners.session(fixture.marmot, EXISTING_HEX))
        }

    /** Loss of the signer reply still completes disconnect when the local binding was erased. */
    @Test
    fun disconnectFinishesLocallyWhenSignerTimesOut() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val session = allocateSession().apply { logoutFailure = Nip46ErrorFfi.Timeout() }
            fixture.state.remoteSigners.adopt(fixture.marmot, REMOTE_HEX, session)

            runWithMainLooperPumping { fixture.state.disconnectRemoteSigner(REMOTE_HEX) }

            assertEquals(1, session.logoutCalls)
            assertEquals(
                RemoteSignerHealth.PairingEnded,
                fixture.state.remoteSigners
                    .status(REMOTE_HEX)
                    ?.health,
            )
            assertNull(fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
            assertTrue(fixture.removalTargets.isEmpty())
        }

    /** A slow remote logout leaves the account lifetime available and its result cannot clear a replacement. */
    @Test
    fun disconnectKeepsAccountLifetimeAvailableDuringRemoteLogout() =
        runBlocking {
            val fixture = Fixture(firstRun = false)
            val logoutStarted = CompletableDeferred<Unit>()
            val finishLogout = CompletableDeferred<Unit>()
            val session =
                allocateSession().apply {
                    beforeLogout = {
                        logoutStarted.complete(Unit)
                        finishLogout.await()
                    }
                }
            val replacement = allocateSession()
            fixture.state.remoteSigners.adopt(fixture.marmot, REMOTE_HEX, session)

            runWithMainLooperPumping {
                coroutineScope {
                    val disconnect = async { fixture.state.disconnectRemoteSigner(REMOTE_HEX) }
                    logoutStarted.await()
                    fixture.state.withAccountLifetime {
                        assertFalse(disconnect.isCompleted)
                        fixture.state.remoteSigners.adopt(fixture.marmot, REMOTE_HEX, replacement)
                    }
                    finishLogout.complete(Unit)
                    disconnect.await()
                }
            }

            assertSame(replacement, fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))
            val status = fixture.state.remoteSigners.status(REMOTE_HEX)
            assertEquals(RemoteSignerHealth.Paired, status?.health)
        }

    /** A failed restore still allows retrying local removal through the account. */
    @Test
    fun disconnectRetriesLocalRemovalWithoutARestoredHandle() =
        runBlocking {
            val fixture = Fixture(firstRun = false, persistedRemoteLabel = REMOTE_LABEL)
            val storageFailure = MarmotKitException.Nip46(Nip46ErrorFfi.Storage())
            fixture.nip46ResumeFailure = storageFailure
            fixture.nip46RemoveFailure = storageFailure
            runWithMainLooperPumping {
                fixture.state.resumeRemoteSigner(fixture.marmot, REMOTE_LABEL, REMOTE_HEX)
            }
            assertEquals(
                RemoteSignerHealth.Unreachable,
                fixture.state.remoteSigners
                    .status(REMOTE_HEX)
                    ?.health,
            )
            assertNull(fixture.state.remoteSigners.session(fixture.marmot, REMOTE_HEX))

            runWithMainLooperPumping { fixture.state.disconnectRemoteSigner(REMOTE_HEX) }
            assertEquals(
                RemoteSignerHealth.DisconnectIncomplete,
                fixture.state.remoteSigners
                    .status(REMOTE_HEX)
                    ?.health,
            )

            fixture.nip46RemoveFailure = null
            runWithMainLooperPumping { fixture.state.disconnectRemoteSigner(REMOTE_HEX) }
            assertEquals(listOf(REMOTE_LABEL, REMOTE_LABEL), fixture.removalTargets.toList())
            assertEquals(
                RemoteSignerHealth.PairingEnded,
                fixture.state.remoteSigners
                    .status(REMOTE_HEX)
                    ?.health,
            )
        }

    /** Pumps Robolectric's main looper until [controller] finishes its initial subscription and preflight. */
    private suspend fun awaitControllerSettled(controller: AccountSetupController) {
        withTimeout(3_000) {
            while (!controller.state.value.error &&
                (controller.state.value.snapshot == null || controller.state.value.busy)
            ) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
        assertFalse("setup reconnect must succeed", controller.state.value.error)
    }

    /** Executes [block] on Main.immediate while advancing Robolectric's looper across IO hops. */
    private suspend fun <T> runWithMainLooperPumping(block: suspend () -> T): T =
        coroutineScope {
            val call = async(Dispatchers.Main.immediate) { withTimeout(3_000) { block() } }
            try {
                while (!call.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                    delay(1L)
                }
                call.await()
            } finally {
                call.cancel()
            }
        }

    private class Fixture(
        firstRun: Boolean,
        persistedRemoteLabel: String? = null,
    ) {
        val calls = ConcurrentLinkedQueue<String>()
        val openedSubscriptions = AtomicInteger()
        val closedSubscriptions = AtomicInteger()
        val resumedSession = AtomicReference<ScriptedNip46Session?>(null)
        val existing = AccountSummaryFfi(EXISTING_LABEL, EXISTING_HEX, true, false, false, true, false)
        val remote = AccountSummaryFfi(persistedRemoteLabel ?: REMOTE_HEX, REMOTE_HEX, false, true, false, true, false)
        var pending = setupSnapshot(actions = emptyList()).copy(accountIdHex = REMOTE_HEX)
        var recoveryRequired = false
        var beginNip46Failure: MarmotKitException? = null
        var nip46LoginFailure: MarmotKitException? = null
        var nip46ResumeFailure: MarmotKitException? = null
        var nip46RemoveFailure: MarmotKitException? = null
        val removalTargets = ConcurrentLinkedQueue<String>()
        var onBeginNip46Onboarding: ((Nip46SessionFfi, OnboardingOptionsFfi) -> OnboardingSnapshotFfi)? = null

        /** The last legacy login's arguments, without the suspend continuation. */
        @Volatile var nip46LoginArguments: List<Any?>? = null

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                val name = method.name.substringBefore('-')
                calls += name
                when (name) {
                    "beginNip46Onboarding" -> {
                        beginNip46Failure?.let { return@newProxyInstance failSuspendedCall(arguments, it) }
                        val session = arguments?.get(0) as Nip46SessionFfi
                        val options = arguments[1] as OnboardingOptionsFfi
                        onBeginNip46Onboarding?.invoke(session, options) ?: pending
                    }
                    "nip46Login" -> {
                        nip46LoginArguments = arguments?.dropLast(1)
                        nip46LoginFailure?.let { return@newProxyInstance failSuspendedCall(arguments, it) }
                        remote
                    }
                    "nip46Remove" -> {
                        removalTargets += arguments?.firstOrNull() as String
                        nip46RemoveFailure?.let { return@newProxyInstance failSuspendedCall(arguments, it) }
                        Unit
                    }
                    "nip46Resume" -> {
                        nip46ResumeFailure?.let { return@newProxyInstance failSuspendedCall(arguments, it) }
                        resumedSession.get()
                            ?: failSuspendedCall(arguments, MarmotKitException.Nip46(Nip46ErrorFfi.Unavailable()))
                    }
                    "listAccounts" -> if (firstRun) listOf(remote) else listOf(existing, remote)
                    "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                    "automaticFetchPolicy" -> NativeFetchPolicyFixture().policy
                    "setAutomaticFetchPolicy" -> Unit
                    "beginNetworkClassUpdate" -> "fixture-generation"
                    "setRuntimeNetworkClass" -> true
                    "accountUnreadSummary", "chatList" -> emptyList<Any>()
                    "onboardingRecoveryRequired" -> arguments?.firstOrNull() == REMOTE_HEX && recoveryRequired
                    "onboardingSnapshot" -> pending.takeIf { arguments?.firstOrNull() == REMOTE_HEX }
                    "subscribeOnboarding" -> subscription()
                    "runOnboarding", "setOnboardingDiscoveryRelays" -> pending
                    // MDK keeps the account restricted, as after an earlier restricted sign-in.
                    "accountSelectedRelaysOnly" -> true
                    "cancelOnboarding" -> Unit
                    "recoverOnboarding" -> Unit
                    "toString" -> "RemoteSignerOnboardingMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Unexpected Marmot call: $name")
                }
            } as MarmotInterface

        val state: WhiteNoiseAppState

        init {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val accounts =
                if (firstRun) emptyList() else listOfNotNull(existing, remote.takeIf { persistedRemoteLabel != null })
            state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = accounts,
                    activeAccountRef = if (firstRun) null else existing.label,
                    initialMarmotRuntime = AppMarmotRuntime("test", marmot),
                    profileReader = { null },
                    notificationReceiverTimeoutMillis = { RECEIVER_TIMEOUT_MS },
                )
            setPhase(if (firstRun) AppPhase.Onboarding else AppPhase.Ready)
        }

        /** Sets the app phase through its private setter to match first-run or Ready shell state. */
        fun setPhase(phase: AppPhase) {
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(state, phase)
        }

        /** Swaps the state's active Marmot runtime to simulate runtime replacement mid-handoff. */
        fun replaceRuntime(replacement: MarmotInterface) {
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime("replacement", replacement))
        }

        /** Allocates an inert fake onboarding subscription and tracks its open/close balance. */
        private fun subscription(): OnboardingSubscription {
            openedSubscriptions.incrementAndGet()
            return allocateWithoutConstructor(PendingSubscription::class.java).apply {
                checkpoint = pending
                onClose = { closedSubscriptions.incrementAndGet() }
            }
        }

        /** Delivers [failure] through the suspended UniFFI proxy continuation. */
        private fun failSuspendedCall(
            arguments: Array<out Any?>?,
            failure: MarmotKitException,
        ): Any {
            @Suppress("UNCHECKED_CAST")
            val continuation = arguments?.last() as Continuation<Any?>
            continuation.resumeWithException(failure)
            return COROUTINE_SUSPENDED
        }
    }

    private class PendingSubscription : OnboardingSubscription(NoPointer) {
        lateinit var checkpoint: OnboardingSnapshotFfi
        lateinit var onClose: () -> Unit

        /** Returns the initial scripted onboarding checkpoint. */
        override fun snapshot() = checkpoint

        /** Ends the fake update stream after delivering the initial snapshot. */
        override suspend fun next(): OnboardingSnapshotFfi? = null

        /** Records subscription cleanup without touching native handles. */
        override fun close() = onClose()
    }

    private class ScriptedNip46Session : Nip46SessionFfi(NoPointer) {
        var statusValue = Nip46StatusFfi(Nip46StateFfi.READY, null, null, null, 1u)
        var connectCalls = 0
        var logoutCalls = 0
        var logoutFailure: Nip46ErrorFfi? = null
        var onConnect: () -> String = { REMOTE_HEX }
        lateinit var beforeLogout: suspend () -> Unit

        /** Returns the scripted local NIP-46 session status. */
        override fun status(): Nip46StatusFfi = statusValue

        /** Records a reconnect attempt and returns the scripted account id. */
        override suspend fun connect(): String {
            connectCalls += 1
            return onConnect()
        }

        /** Runs an optional suspension, then records MDK's post-logout local status. */
        override suspend fun logout() {
            logoutCalls += 1
            beforeLogout()
            val failure = logoutFailure
            // MDK clears the local binding even when the network request fails. It retains only a storage error.
            statusValue = Nip46StatusFfi(Nip46StateFfi.LOGGED_OUT, failure as? Nip46ErrorFfi.Storage, null, null, 2u)
            if (failure != null) throw MarmotKitException.Nip46(failure)
        }
    }

    companion object {
        /** Allocates a ready scripted NIP-46 session without triggering native UniFFI cleaners. */
        private fun allocateSession(): ScriptedNip46Session =
            allocateWithoutConstructor(ScriptedNip46Session::class.java).apply {
                statusValue = Nip46StatusFfi(Nip46StateFfi.READY, null, null, null, 1u)
                connectCalls = 0
                logoutCalls = 0
                onConnect = { REMOTE_HEX }
                beforeLogout = {}
            }

        /** Allocates a UniFFI fake subclass via Unsafe so Robolectric skips native cleaner registration. */
        @Suppress("UNCHECKED_CAST")
        private fun <T : Any> allocateWithoutConstructor(type: Class<T>): T {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
        }
    }
}
