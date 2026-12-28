package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.ui.onboarding.setup.AccountSetupController
import dev.ipf.whitenoise.android.ui.onboarding.setup.SETUP_TEST_ACCOUNT
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Holds `Marmot.start()` while a test looks at what startup already opened, and the accounts and checks it uses. */
internal abstract class StoredChatsBeforeNativeStartTestBase {
    protected val context: Context = RuntimeEnvironment.getApplication()

    /** Fails the log purge that runs behind native start, once; [logReads] counts its runs. */
    protected fun failTheFirstStepBehindNativeStart(
        fixture: NotificationBootstrapTestFixture,
        logReads: AtomicInteger = AtomicInteger(),
    ) {
        fixture.appState.preferences
            .edit()
            .putBoolean(DiagnosticsInvitation.PURGE_KEY, true)
            .commit()
        fixture.onAuditLogFiles = {
            if (logReads.incrementAndGet() == 1) throw LinkageError("synthetic failure after start")
            emptyList()
        }
    }

    /** An Amber counts as on record only with the certificate it was installed with. */
    protected fun recordAmber(accountId: String = SELF) {
        context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
        assertTrue("Amber is on record", Nip55.saveSignerPackage(context, accountId, Nip55.AMBER_PACKAGE))
    }

    /** A draft inside a read-only folder is what keeps a recorded wipe from finishing. */
    protected fun saveVoiceDraft(): File {
        val store = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
        val key = VoiceNoteKey(SELF, GROUP)
        val capture = store.recordingDirectory(key).resolve("voice-fixture.m4a")
        capture.writeBytes(minimalCleanM4aBytes())
        return checkNotNull(store.commit(key, capture, 2_000L, stopReason = null)).file
    }

    /** Holds the first read that opens [label] until startup failed on the account list it reads after native start. */
    protected fun openingWhileStartupFails(label: String) {
        val reading = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val chosen = AtomicBoolean()
        val heldUntilTheError = AtomicBoolean()
        val holdOnce = { account: String ->
            if (account == label && chosen.compareAndSet(true, false)) {
                reading.countDown()
                heldUntilTheError.set(failed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            }
        }
        withHeldStart(
            listOf(account(), account(label)),
            onboarding = {
                holdOnce(it)
                unfinishedSetup(it)
            },
            onRows = holdOnce,
            onAccountsAfterStart = { error("synthetic failure after start") },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            chosen.set(true)
            val choice = async { runCatching { select(fixture, label) } }
            awaitMeanwhile("the chosen account is being read") { reading.count == 0L }
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            failed.countDown()
            choice.await()
            assertTrue("startup failed while the account was still being read", heldUntilTheError.get())
            assertTrue("the error stays", fixture.appState.phase is AppPhase.Failed)
            assertNull("no setup covers the error", fixture.appState.accountSetup.controller)
        }
    }

    /** Runs [check] with native start held, then releases it. [onRuntimeStart] may change the stored accounts. */
    protected fun withHeldStart(
        accounts: List<AccountSummaryFfi>,
        rememberedAccount: String? = accounts.firstOrNull()?.label,
        onRuntimeStart: (MutableList<AccountSummaryFfi>) -> Unit = {},
        onRows: (String) -> Unit = {},
        onboarding: ((String) -> OnboardingSnapshotFfi?)? = null,
        onNotificationSettings: (String) -> Unit = {},
        onAccountsAfterStart: () -> Unit = {},
        onAccountsRead: () -> Unit = {},
        onNip46Resume: ((String) -> Boolean)? = null,
        onLegacyIdentityLogin: ((MutableList<AccountSummaryFfi>) -> AccountSummaryFfi)? = null,
        onWipe: (String) -> Unit = {},
        wipeCompletes: Boolean = true,
        receiverHeld: Boolean = false,
        prepare: (NotificationBootstrapTestFixture) -> Unit = {},
        check: suspend CoroutineScope.(NotificationBootstrapTestFixture, Deferred<Unit>) -> Unit,
    ) = runBlocking {
        val stored = CopyOnWriteArrayList(accounts)
        NotificationBootstrapTestFixture(
            context = context,
            initiallyBlockRuntimeStartSynchronously = true,
            initiallyBlockSubscriptions = receiverHeld,
            receiverTimeoutMillis = if (receiverHeld) RECEIVER_HELD_MS else RECEIVER_TIMEOUT_MS,
            accounts = stored,
            initialActiveAccountRef = rememberedAccount,
            emitStartupNotification = false,
            localDisplayName = null,
            onRuntimeStart = { onRuntimeStart(stored) },
            onListAccountsAfterStart = onAccountsAfterStart,
            onListAccounts = onAccountsRead,
            onNip46Resume = onNip46Resume,
            onOnboardingSnapshot = onboarding,
            onBeginOnboarding =
                onLegacyIdentityLogin?.let { { throw MarmotKitException.OnboardingActionUnavailable() } },
            onLegacyIdentityLogin = onLegacyIdentityLogin?.let { login -> { login(stored) } },
            onUserProfile = { null },
            onNotificationSettings = {
                onNotificationSettings(it)
                null
            },
            onSignOutAccount = { stored.signOut(it) },
            onSignOutAndWipe = { label ->
                onWipe(label)
                if (wipeCompletes) stored.removeAll { it.label == label }
                wipeOutcome(wipeCompletes)
            },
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

    /** Blocks a native fixture thread while [held] is true, and fails instead of waiting forever. */
    protected fun blockWhile(held: () -> Boolean) = runBlocking { withTimeout(TIMEOUT_MS) { while (held()) delay(1L) } }

    /** Waits for [reached], which must not depend on what the test still holds. */
    protected suspend fun awaitMeanwhile(
        what: String,
        reached: () -> Boolean,
    ) {
        withTimeoutOrNull(TIMEOUT_MS) { while (!reached()) delay(1L) }
        assertTrue(what, reached())
    }

    /** Account data the open chats loaded into memory, with an entry of [SELF]. */
    protected suspend fun memoryOfTheOpenChats(fixture: NotificationBootstrapTestFixture) =
        fixture.onMain {
            ScopedSet<String>(fixture.appState.accountScopedCaches, "opened stored chats", 1).apply { add(SELF) }
        }

    /** MarmotKit's answer to a wipe that removed the account, or could not remove its local data. */
    protected fun wipeOutcome(completed: Boolean) =
        WipeOutcomeFfi(
            groupsLeft = 0u,
            groupLeaveFailures = emptyList(),
            keyPackagesDeleted = 1u,
            keyPackageFailures = emptyList(),
            localCleanup = LocalCleanupReportFfi(completed = completed, reason = null),
            groupsLeftToSiblings = 0u,
            siblingsNotReached = false,
        )

    /** A block list whose runtime is closed. */
    protected fun endedBlockList() =
        object : BlockListSubscriptionInterface {
            override fun snapshot() = BlockListSnapshotFfi(revision = 1uL, users = emptyList())

            override suspend fun next(): BlockListSnapshotFfi? = null
        }

    /** Selects [label] the way the account list does. */
    protected suspend fun select(
        fixture: NotificationBootstrapTestFixture,
        label: String,
    ) = fixture.onMain { fixture.appState.setActiveAccount(label) }

    /** Marks [label] signed out in the native account list. */
    protected fun MutableList<AccountSummaryFfi>.signOut(label: String) {
        replaceAll { if (it.label == label) it.copy(signedOut = true) else it }
    }

    /** Waits for [phase] while native start is still held, and fails naming that moment when it never comes. */
    protected suspend fun awaitPhase(
        fixture: NotificationBootstrapTestFixture,
        phase: AppPhase,
    ) {
        withTimeoutOrNull(TIMEOUT_MS) { while (fixture.appState.phase != phase) delay(1L) }
        assertEquals("the phase while native start still runs", phase, fixture.appState.phase)
    }

    /** The one account whose setup is unfinished. */
    protected fun unfinishedSetup(label: String) = setupSnapshot().takeIf { label == SETUP_TEST_ACCOUNT }

    /** Chooses the account that still needs setup while native start is held, and returns its open setup. */
    protected suspend fun openSetup(fixture: NotificationBootstrapTestFixture): AccountSetupController {
        withTimeoutOrNull(TIMEOUT_MS) { select(fixture, SETUP_TEST_ACCOUNT) }
        assertFalse("native start still runs", fixture.appState.nativeStart.isFinished())
        return checkNotNull(fixture.appState.accountSetup.controller) { "the setup opens during native start" }
    }

    /** The startup error is on screen, and its Retry opens the chats again. */
    protected suspend fun assertTheErrorReplacesTheSetup(
        fixture: NotificationBootstrapTestFixture,
        bootstrap: Deferred<Unit>,
    ) {
        bootstrap.await()
        assertTrue(fixture.appState.phase is AppPhase.Failed)
        assertNull("no setup covers the error", fixture.appState.accountSetup.controller)
        assertNull("a failed runtime is closed", fixture.appState.marmotOrNull())
        fixture.retryBootstrap()
        assertEquals("Retry starts MarmotKit again", 2, fixture.runtimeStartCalls.get())
        assertEquals(AppPhase.Ready, fixture.appState.phase)
        assertEquals(SELF, fixture.appState.activeAccountRef)
    }

    /** "Later" leaves the open setup, and must not return to an account that is signed out. */
    protected suspend fun assertLaterShowsTheSavedProfiles(fixture: NotificationBootstrapTestFixture) {
        // It waits for setup jobs on the main thread, which only runs them while the fixture pumps its looper.
        fixture.onMain { fixture.appState.accountSetup.later() }
        assertNull(fixture.appState.activeAccountRef)
        assertEquals(AppPhase.Onboarding, fixture.appState.phase)
    }

    /** Gives a wrong early open the time a right one needs, several times over. */
    protected suspend fun assertStaysLoading(fixture: NotificationBootstrapTestFixture) {
        delay(SETTLE_MS)
        assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
    }

    /** The groups the first chat-list frame was seeded with. */
    protected fun seededGroupIds(fixture: NotificationBootstrapTestFixture) =
        fixture.appState
            .consumeAccountSwitchLocalSnapshot(SELF)
            ?.rows
            ?.map(ChatListRowFfi::groupIdHex)

    /** A signed-in local-key account unless told otherwise. */
    protected fun account(
        label: String = SELF,
        signedOut: Boolean = false,
        external: Boolean = false,
    ) = AccountSummaryFfi(label, label, !external, external, signedOut, false, false)

    /** One stored chat. */
    protected fun row() = stateBChatRow().copy(groupIdHex = GROUP, title = "Stored", groupName = "Stored")

    protected companion object {
        const val TIMEOUT_MS = 5_000L
        const val SETTLE_MS = 500L
        const val RECEIVER_TIMEOUT_MS = 100L
        const val RECEIVER_HELD_MS = 60_000L
        val SELF = "11".repeat(32)
        val OTHER = "22".repeat(32)
        val THIRD = "33".repeat(32)
        val GROUP = "aa".repeat(32)
    }
}
