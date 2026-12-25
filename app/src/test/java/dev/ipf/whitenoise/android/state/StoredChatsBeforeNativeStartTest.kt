package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.ui.onboarding.setup.SETUP_TEST_ACCOUNT
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Chats already on the device open while `Marmot.start()` still runs, and only for an account that may show them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoredChatsBeforeNativeStartTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun storedChatsOpenWhileNativeStartIsStillRunning() =
        withHeldStart(listOf(account())) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            assertEquals(SELF, fixture.appState.activeAccountRef)
            assertEquals(listOf(GROUP), seededGroupIds(fixture))
            assertFalse("startup is not over before native start is", bootstrap.isCompleted)
            assertFalse(fixture.appState.bootstrapCompleted)
            assertFalse("background reads wait for the started runtime", fixture.appState.runtimeStarted)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertTrue(fixture.appState.bootstrapCompleted)
            assertTrue(fixture.appState.runtimeStarted)
            assertEquals(1, fixture.runtimeStartCalls.get())
        }

    @Test
    fun aSignedOutAccountShowsNothing() =
        withHeldStart(listOf(account(signedOut = true))) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
            assertNull(fixture.appState.activeAccountRef)
        }

    /** The chats wait until MDK takes the Amber callback, not for the rest of its registration, which needs start. */
    @Test
    fun anAmberAccountOpensOnceMdkHasItsSigner() {
        val takeSigner = CountDownLatch(1)
        val endRegistration = CountDownLatch(1)
        withHeldStart(
            listOf(account(external = true)),
            prepare = {
                recordAmber()
                it.onSignerRegistration = { signer ->
                    takeSigner.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    signer.publicKey()
                    endRegistration.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            takeSigner.countDown()
            awaitPhase(fixture, AppPhase.Ready)
            assertTrue(fixture.registeredExternalSigners.containsKey(SELF))
            assertEquals("the registration still runs", 1L, endRegistration.count)
            assertFalse(bootstrap.isCompleted)
            endRegistration.countDown()
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(1, fixture.signerRegistrationCalls.get())
        }
    }

    /** A signer MDK refuses must not keep the stored chats closed. */
    @Test
    fun anAmberAccountOpensWhenItsRegistrationFails() =
        withHeldStart(
            listOf(account(external = true)),
            prepare = {
                recordAmber()
                it.onSignerRegistration = { error("synthetic registration failure") }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            assertFalse(bootstrap.isCompleted)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }

    /** MDK restores a remote signer inside native start, even for an account that also has an Amber on record. */
    @Test
    fun anAccountWithARemoteSignerWaitsForNativeStart() =
        withHeldStart(
            listOf(account(external = true)),
            prepare = {
                recordAmber()
                it.appState.rememberRemoteSignerAccount(SELF, remote = true)
            },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            assertEquals(0, fixture.signerRegistrationCalls.get())
            fixture.allowRuntimeStart()
            bootstrap.await()
        }

    /** Without a recorded signer the app cannot tell Amber from a remote signer, so it keeps the old order. */
    @Test
    fun anAccountWithAnUnknownExternalSignerWaitsForNativeStart() =
        withHeldStart(listOf(account(external = true))) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }

    /** An unfinished account setup must reopen as setup, never as a chat list. */
    @Test
    fun anAccountStillBeingSetUpWaitsForNativeStart() =
        withHeldStart(listOf(account(SETUP_TEST_ACCOUNT)), onboarding = { setupSnapshot() }) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
        }

    /** Native start can sign an account out, for example when its other devices removed this one. */
    @Test
    fun anAccountSignedOutDuringNativeStartIsLeft() =
        withHeldStart(listOf(account()), onRuntimeStart = { it.signOut(SELF) }) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
            assertNull(fixture.appState.activeAccountRef)
        }

    /** The person's own choice wins over the account startup picks when native start signed the open one out. */
    @Test
    fun anAccountChosenWhileStartupLeavesASignedOutOneStaysOpen() {
        var choose: (() -> Unit)? = null
        withHeldStart(
            listOf(account(), account(OTHER), account(THIRD)),
            onRuntimeStart = { it.signOut(SELF) },
            onRows = {
                if (it == OTHER) choose?.invoke()
                // Startup must wait for this slow landing: a failure would show before the choice hides it.
                if (it == THIRD) Thread.sleep(SETTLE_MS)
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val handoff = fixture.appState.accountSwitchHandoff
            val chosen = CompletableDeferred<Deferred<Boolean>>()
            choose = {
                val startupPicksOther = handoff.captureForAccount(SELF) == null
                if (startupPicksOther && !chosen.isCompleted) {
                    val before = handoff.capture()
                    chosen.complete(async { select(fixture, THIRD) })
                    while (handoff.isCurrent(before)) Thread.sleep(1L)
                }
            }
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals("startup ends without an error", AppPhase.Ready, fixture.appState.phase)
            assertTrue("the choice was made while startup opened another account", chosen.isCompleted)
            assertTrue(chosen.await().await())
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(THIRD, fixture.appState.activeAccountRef)
        }
    }

    /** Startup must not go back to the account it opened first. */
    @Test
    fun switchingAccountsDuringNativeStartKeepsTheChosenOne() =
        withHeldStart(listOf(account(), account(OTHER))) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            assertTrue(withTimeout(TIMEOUT_MS) { select(fixture, OTHER) })
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertFalse("the switch did not wait for native start", bootstrap.isCompleted)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(OTHER, fixture.appState.activeAccountRef)
        }

    /** MDK orders the native sign-out with start; startup must not reopen the account when start returns. */
    @Test
    fun signingOutDuringNativeStartStaysSignedOut() =
        withHeldStart(listOf(account())) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            assertEquals(SignOutCompletion.Complete, fixture.onMain { fixture.appState.signOutActiveAccount() })
            assertFalse("native start still runs", bootstrap.isCompleted)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
            assertNull(fixture.appState.activeAccountRef)
            assertTrue(fixture.appState.bootstrapCompleted)
        }

    /** Signing out moves on to the next account, and startup leaves that one open. */
    @Test
    fun signingOutDuringNativeStartOpensTheNextAccount() =
        withHeldStart(listOf(account(), account(OTHER))) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            assertEquals(SignOutCompletion.Complete, fixture.onMain { fixture.appState.signOutActiveAccount() })
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(OTHER, fixture.appState.activeAccountRef)
        }

    /** A start past its deadline leaves the readable chats alone instead of showing the timeout error. */
    @Test
    fun aSlowNativeStartKeepsTheOpenChats() =
        withHeldStart(listOf(account())) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.bootstrapActionableTimeoutMillis = 1L
            fixture.bootstrap()
            assertFalse("native start still runs", bootstrap.isCompleted)
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }

    /** Stored chats must not hide a runtime that cannot start. */
    @Test
    fun aFailedNativeStartReplacesTheOpenChatsAndCanBeRetried() {
        val starts = AtomicInteger()
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { _ -> if (starts.incrementAndGet() == 1) error("synthetic start failure") },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            assertNull("a failed runtime is closed", fixture.appState.marmotOrNull())
            assertNull("its receipt subscription is closed", fixture.appState.startupReceiptSubscription)
            assertTrue(fixture.appState.nativeStart.isFinished())
            fixture.retryBootstrap()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(2, fixture.runtimeStartCalls.get())
        }
    }

    /**
     * When start fails while no screen shows the error, the next startup reuses the open chats, whose block list
     * ended with the failed runtime.
     */
    @Test
    fun chatsKeptFromAFailedNativeStartGetTheirBlockListBack() {
        val starts = AtomicInteger()
        val blockListOpens = AtomicInteger()
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { _ -> if (starts.incrementAndGet() == 1) error("synthetic start failure") },
            prepare = {
                it.appState.liveSubscriptionOverrides.blockList = { _ ->
                    blockListOpens.incrementAndGet()
                    endedBlockList()
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.onMain { fixture.appState.bindBlockListMirror(SELF) }
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            assertEquals(1, blockListOpens.get())
            fixture.bootstrap()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            fixture.onMain { withTimeoutOrNull(TIMEOUT_MS) { while (blockListOpens.get() < 2) delay(1L) } }
            assertEquals("the kept chats subscribe again", 2, blockListOpens.get())
        }
    }

    /** A job cancelled before its first step never runs its body, yet startup and a wipe wait for its result. */
    @Test
    fun aNativeStartCancelledBeforeItRunsStillReportsAResult() =
        withHeldStart(listOf(account())) { fixture, bootstrap ->
            fixture.allowRuntimeStart()
            bootstrap.await()
            val appState = fixture.appState
            // The listener may be waiting for the main thread, which only runs here while it is pumped.
            fixture.runWithMainLooperPumping { appState.notificationJob.cancelAndJoin() }
            appState.notificationScope.cancel()
            appState.launchNativeStart(checkNotNull(appState.marmotOrNull()))
            val result = withTimeoutOrNull(TIMEOUT_MS) { appState.nativeStart.result() }
            assertTrue("the cancelled start reports a failure", result?.isFailure == true)
            assertEquals("it never ran", 1, fixture.runtimeStartCalls.get())
            assertNull(appState.startupReceiptSubscription)
        }

    /** Wiping an account stops the listener job, which also runs native start; stopping it early would fail startup. */
    @Test
    fun wipingAnAccountWaitsForNativeStart() =
        withHeldStart(listOf(account())) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val teardown = fixture.appState.runtimeListenerTeardownOwner
            val stopped = async { fixture.runWithMainLooperPumping { teardown.stopForAccountTeardown() } }
            delay(SETTLE_MS)
            assertFalse(stopped.isCompleted)
            assertTrue("the wipe does not cancel the running start", fixture.appState.notificationJob.isActive())
            fixture.allowRuntimeStart()
            withTimeout(TIMEOUT_MS) { stopped.await() }
            bootstrap.await()
            assertFalse("native start itself succeeded", fixture.appState.phase is AppPhase.Failed)
        }

    /** A recorded wipe that cannot finish keeps the account closed, whether or not native start is over. */
    @Test
    fun anAccountWithAnUnfinishedWipeStaysClosed() {
        val draft = saveVoiceDraft()
        val directory = checkNotNull(draft.parentFile)
        try {
            withHeldStart(
                listOf(account()),
                prepare = {
                    val wipe = AccountWipeCleanup(SELF, null, removed = true)
                    assertTrue(it.appState.accountWipeCleanupJournal().record(wipe))
                    assertTrue(directory.setWritable(false))
                },
            ) { fixture, bootstrap ->
                delay(SETTLE_MS)
                assertNotEquals(AppPhase.Ready, fixture.appState.phase)
                fixture.allowRuntimeStart()
                bootstrap.await()
                assertNotEquals(AppPhase.Ready, fixture.appState.phase)
                assertTrue(draft.isFile)
            }
        } finally {
            assertTrue(directory.setWritable(true))
        }
    }

    /** An Amber counts as on record only with the certificate it was installed with. */
    private fun recordAmber() {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        assertTrue("Amber is on record", Nip55.saveSignerPackage(context, SELF, Nip55.AMBER_PACKAGE))
    }

    /** A draft inside a read-only folder is what keeps a recorded wipe from finishing. */
    private fun saveVoiceDraft(): File {
        val store = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
        val key = VoiceNoteKey(SELF, GROUP)
        val capture = store.recordingDirectory(key).resolve("voice-fixture.m4a")
        capture.writeBytes(minimalCleanM4aBytes())
        return checkNotNull(store.commit(key, capture, 2_000L, stopReason = null)).file
    }

    /** Runs [check] with native start held, then releases it. [onRuntimeStart] may change the stored accounts. */
    private fun withHeldStart(
        accounts: List<AccountSummaryFfi>,
        onRuntimeStart: (MutableList<AccountSummaryFfi>) -> Unit = {},
        onRows: (String) -> Unit = {},
        onboarding: ((String) -> OnboardingSnapshotFfi?)? = null,
        prepare: (NotificationBootstrapTestFixture) -> Unit = {},
        check: suspend CoroutineScope.(NotificationBootstrapTestFixture, Deferred<Unit>) -> Unit,
    ) = runBlocking {
        val stored = CopyOnWriteArrayList(accounts)
        NotificationBootstrapTestFixture(
            context = context,
            initiallyBlockRuntimeStartSynchronously = true,
            accounts = stored,
            emitStartupNotification = false,
            localDisplayName = null,
            onRuntimeStart = { onRuntimeStart(stored) },
            onOnboardingSnapshot = onboarding,
            onUserProfile = { null },
            onSignOutAccount = { stored.signOut(it) },
            onPresentedChatList = {
                onRows(it)
                listOf(row())
            },
        ).use { fixture ->
            prepare(fixture)
            val bootstrap = async { fixture.bootstrap() }
            try {
                withTimeout(TIMEOUT_MS) { while (fixture.runtimeStartCalls.get() == 0) delay(1L) }
                check(fixture, bootstrap)
            } finally {
                fixture.allowRuntimeStart()
            }
        }
    }

    /** A block list whose runtime is closed. */
    private fun endedBlockList() =
        object : BlockListSubscriptionInterface {
            override fun snapshot() = BlockListSnapshotFfi(revision = 1uL, users = emptyList())

            override suspend fun next(): BlockListSnapshotFfi? = null
        }

    /** Selects [label] the way the account list does. */
    private suspend fun select(
        fixture: NotificationBootstrapTestFixture,
        label: String,
    ) = fixture.onMain { fixture.appState.setActiveAccount(label) }

    /** Marks [label] signed out in the native account list. */
    private fun MutableList<AccountSummaryFfi>.signOut(label: String) {
        replaceAll { if (it.label == label) it.copy(signedOut = true) else it }
    }

    /** Waits for [phase] while native start is still held, and fails naming that moment when it never comes. */
    private suspend fun awaitPhase(
        fixture: NotificationBootstrapTestFixture,
        phase: AppPhase,
    ) {
        withTimeoutOrNull(TIMEOUT_MS) { while (fixture.appState.phase != phase) delay(1L) }
        assertEquals("the phase while native start still runs", phase, fixture.appState.phase)
    }

    /** Gives a wrong early open the time a right one needs, several times over. */
    private suspend fun assertStaysLoading(fixture: NotificationBootstrapTestFixture) {
        delay(SETTLE_MS)
        assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
    }

    /** The groups the first chat-list frame was seeded with. */
    private fun seededGroupIds(fixture: NotificationBootstrapTestFixture) =
        fixture.appState
            .consumeAccountSwitchLocalSnapshot(SELF)
            ?.rows
            ?.map(ChatListRowFfi::groupIdHex)

    /** A signed-in local-key account unless told otherwise. */
    private fun account(
        label: String = SELF,
        signedOut: Boolean = false,
        external: Boolean = false,
    ) = AccountSummaryFfi(label, label, !external, external, signedOut, false, false)

    /** One stored chat. */
    private fun row() = stateBChatRow().copy(groupIdHex = GROUP, title = "Stored", groupName = "Stored")

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val SETTLE_MS = 500L
        val SELF = "11".repeat(32)
        val OTHER = "22".repeat(32)
        val THIRD = "33".repeat(32)
        val GROUP = "aa".repeat(32)
    }
}
