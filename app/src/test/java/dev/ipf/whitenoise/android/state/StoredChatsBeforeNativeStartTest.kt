package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.notifications.sha256Hex
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequest
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotRequests
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotWorker
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.SignUpStage
import dev.ipf.whitenoise.android.ui.onboarding.setup.SETUP_TEST_ACCOUNT
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Chats already on the device open while `Marmot.start()` still runs, and only for an account that may show them. */
@Suppress("LargeClass") // Consolidates the 43 native-start early-open regression cases under one fixture.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class StoredChatsBeforeNativeStartTest : StoredChatsBeforeNativeStartTestBase() {
    @Test
    fun storedChatsOpenWhileNativeStartIsStillRunning() =
        withHeldStart(listOf(account())) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            assertEquals(SELF, fixture.appState.activeAccountRef)
            assertEquals(listOf(GROUP), seededGroupIds(fixture))
            assertFalse("startup is not over before native start is", bootstrap.isCompleted)
            assertFalse(fixture.appState.bootstrapCompleted)
            assertFalse("background reads wait for the started runtime", fixture.appState.runtimeStarted)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue("an account that stays open keeps its loaded data", SELF in memory)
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

    @Test
    fun rememberingAnAbsentAccountHoldsTheFallbackUntilNativeStart() =
        withHeldStart(listOf(account()), rememberedAccount = OTHER) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(SELF, fixture.appState.activeAccountRef)
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }

    @Test
    fun anUnlinkedAccountWithoutAKeyDoesNotHoldTheLinkedLocalAccount() =
        withHeldStart(
            listOf(account(), account(OTHER, signedOut = true).copy(localSigning = false, unlinked = true)),
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            assertEquals(SELF, fixture.appState.activeAccountRef)
            assertFalse(bootstrap.isCompleted)
            fixture.allowRuntimeStart()
            bootstrap.await()
        }

    /** A recorded Amber binding on a second account still holds the remembered local account until native start. */
    @Test
    fun anAmberAccountRegistersAfterNativeStart() =
        withHeldStart(
            listOf(account(), account(OTHER, external = true)),
            prepare = { recordAmber(OTHER) },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            assertEquals(0, fixture.signerRegistrationCalls.get())
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(SELF, fixture.appState.activeAccountRef)
            assertTrue(fixture.registeredExternalSigners.containsKey(OTHER))
            assertEquals(1, fixture.signerRegistrationCalls.get())
        }

    /** An Amber registration failure after startup still allows the account's stored chats to open. */
    @Test
    fun anAmberAccountOpensWhenItsPostStartRegistrationFails() =
        withHeldStart(
            listOf(account(external = true)),
            prepare = {
                recordAmber()
                it.onSignerRegistration = { error("synthetic registration failure") }
            },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            assertEquals(0, fixture.signerRegistrationCalls.get())
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(SELF, fixture.appState.activeAccountRef)
            assertEquals(1, fixture.signerRegistrationCalls.get())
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

    @Test
    fun nativeStartEndingTheFirstProfileDuringItsProjectionNeverPublishesIt() {
        val readingRows = CountDownLatch(1)
        val resumeRows = CountDownLatch(1)
        val refreshingRoster = CountDownLatch(1)
        val resumeRoster = CountDownLatch(1)
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { it.signOut(SELF) },
            onRows = { account ->
                if (account == SELF) {
                    readingRows.countDown()
                    resumeRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
            onAccountsAfterStart = {
                refreshingRoster.countDown()
                resumeRoster.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
        ) { fixture, bootstrap ->
            try {
                awaitMeanwhile("the first profile's rows are held") { readingRows.count == 0L }
                fixture.allowRuntimeStart()
                awaitMeanwhile("native start returned before the rows") { fixture.appState.nativeStart.hasReturned() }
                resumeRows.countDown()
                awaitMeanwhile("the new account inventory is held") { refreshingRoster.count == 0L }
                assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
                assertTrue("the first rows were never published", seededGroupIds(fixture).isNullOrEmpty())
            } finally {
                resumeRows.countDown()
                resumeRoster.countDown()
            }
            bootstrap.await()
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }
    }

    /** The same holds when start removes the account. */
    @Test
    fun anAccountRemovedDuringNativeStartIsLeft() =
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { stored -> stored.removeAll { it.label == SELF } },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertFalse(SELF in memory)
        }

    @Test
    fun anEndedAccountStopsShowingWhileStartupLoadsItsSuccessor() {
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { it.signOut(SELF) },
            onRows = {
                if (it == OTHER) {
                    reading.countDown()
                    resume.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            try {
                awaitMeanwhile("the successor's chat read is held") { reading.count == 0L }
                assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
                assertFalse("the ended account's cached chats are released", SELF in memory)
            } finally {
                resume.countDown()
            }
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(OTHER, fixture.appState.activeAccountRef)
        }
    }

    @Test
    fun anEndedAccountGetsAnActionableTimeoutAfterTheOriginalStartupDeadline() {
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { it.signOut(SELF) },
            prepare = { it.bootstrapActionableTimeoutMillis = TIMEOUT_MS },
            onRows = {
                if (it == OTHER) {
                    reading.countDown()
                    resume.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertFalse(fixture.appState.bootstrapCompleted)
            fixture.bootstrapActionableTimeoutMillis = 1L
            fixture.allowRuntimeStart()
            try {
                fixture.runWithMainLooperPumping {
                    awaitMeanwhile("the successor is still loading") { reading.count == 0L }
                    awaitMeanwhile("loading the successor gets an actionable timeout") {
                        fixture.appState.phase is AppPhase.Failed
                    }
                }
            } finally {
                resume.countDown()
            }
            fixture.runWithMainLooperPumping {
                awaitMeanwhile("the same startup attempt completes") { fixture.appState.bootstrapCompleted }
            }
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertEquals(1, fixture.runtimeStartCalls.get())
        }
    }

    /** The account is left, and what its chats had loaded is gone, however long the notification receiver takes. */
    @Test
    fun anAccountSignedOutDuringNativeStartLeavesNothingInMemory() =
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { it.signOut(SELF) },
            receiverHeld = true,
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            awaitMeanwhile("the account is left before the receiver runs") {
                fixture.appState.phase == AppPhase.Onboarding
            }
            assertNull(fixture.appState.activeAccountRef)
            assertFalse(SELF in memory)
            fixture.allowSubscriptions()
            bootstrap.await()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
        }

    /** A remembered Amber account that native startup signs out never opens its stored chats. */
    @Test
    fun anAmberAccountSignedOutDuringNativeStartStaysClosed() =
        withHeldStart(
            listOf(account(external = true)),
            onRuntimeStart = { it.signOut(SELF) },
            prepare = { recordAmber() },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            assertEquals(0, fixture.signerRegistrationCalls.get())
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
            assertNull(fixture.appState.activeAccountRef)
        }

    /** The next account's unfinished setup opens without selecting that account. */
    @Test
    fun anAccountSignedOutDuringNativeStartLeavesNothingInMemoryForAnotherAccountsSetup() =
        withHeldStart(
            listOf(account(), account(SETUP_TEST_ACCOUNT)),
            onRuntimeStart = { it.signOut(SELF) },
            onboarding = ::unfinishedSetup,
            receiverHeld = true,
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            awaitMeanwhile("the account is left before the receiver runs") {
                fixture.appState.phase == AppPhase.Onboarding
            }
            assertTrue("the other account's setup is open", fixture.appState.accountSetup.controller != null)
            assertFalse(SELF in memory)
            fixture.allowSubscriptions()
            bootstrap.await()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
            assertLaterShowsTheSavedProfiles(fixture)
        }

    /** The same holds when native start was awaited, so the signed-out account never opened. */
    @Test
    fun laterInAnotherAccountsSetupDoesNotOpenTheSignedOutAccount() =
        withHeldStart(
            listOf(account(signedOut = true), account(SETUP_TEST_ACCOUNT)),
            onboarding = ::unfinishedSetup,
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue("the other account's setup is open", fixture.appState.accountSetup.controller != null)
            assertLaterShowsTheSavedProfiles(fixture)
        }

    @Test
    fun laterFinishingDuringSuccessorProjectionKeepsTheEndedChatsHidden() {
        val holdNextUnread = AtomicBoolean(false)
        val readingUnread = CountDownLatch(1)
        val resumeUnread = CountDownLatch(1)
        val readingSuccessorRows = CountDownLatch(1)
        val resumeSuccessorRows = CountDownLatch(1)
        withHeldStart(
            listOf(account(), account(OTHER), account(SETUP_TEST_ACCOUNT)),
            onRuntimeStart = { it.signOut(SELF) },
            onboarding = ::unfinishedSetup,
            onRows = { account ->
                if (account == OTHER) {
                    readingSuccessorRows.countDown()
                    resumeSuccessorRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
            prepare = { fixture ->
                fixture.beforeAccountUnreadSummary = {
                    if (holdNextUnread.compareAndSet(true, false)) {
                        readingUnread.countDown()
                        resumeUnread.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            openSetup(fixture)
            holdNextUnread.set(true)
            val later = async { fixture.onMain { fixture.appState.accountSetup.later() } }
            try {
                awaitMeanwhile("Later drained setup and is reading unreads") { readingUnread.count == 0L }
                fixture.allowRuntimeStart()
                awaitMeanwhile("the signed-out profile's successor is loading") { readingSuccessorRows.count == 0L }
                assertEquals(SELF, fixture.appState.activeAccountRef)
                resumeUnread.countDown()
                later.await()
                assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
                assertTrue(fixture.appState.endedStartupChatsHidden)
            } finally {
                resumeUnread.countDown()
                resumeSuccessorRows.countDown()
            }
            bootstrap.await()
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }
    }

    /** The next account opens at once, while its notification settings still wait for the notification receiver. */
    @Test
    fun anAccountSignedOutDuringNativeStartLeavesNothingInMemoryForTheNextAccount() {
        val settingsReads = CopyOnWriteArrayList<String>()
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { it.signOut(SELF) },
            onNotificationSettings = { settingsReads += it },
            receiverHeld = true,
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            awaitMeanwhile("the next account opens before the receiver runs") {
                fixture.appState.activeAccountRef == OTHER
            }
            assertFalse(SELF in memory)
            delay(SETTLE_MS)
            assertFalse("its notification settings wait for the receiver", OTHER in settingsReads)
            fixture.allowSubscriptions()
            bootstrap.await()
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertTrue("notification settings of the open account", OTHER in settingsReads)
        }
    }

    /** A choice still landing when start signs the open account out is not replaced by the account startup picks. */
    @Test
    fun anAccountChosenBeforeNativeStartSignsTheOpenOneOutStaysOpen() {
        val landing = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        withHeldStart(
            listOf(account(), account(THIRD), account(OTHER)),
            onRuntimeStart = { it.signOut(SELF) },
            onRows = {
                opened += it
                if (it == OTHER) landing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val chosen = async { select(fixture, OTHER) }
            try {
                awaitMeanwhile("the choice starts to land") { OTHER in opened }
                fixture.allowRuntimeStart()
                awaitMeanwhile("the ended account leaves the screen while the choice is held") {
                    fixture.appState.phase == AppPhase.Bootstrapping
                }
            } finally {
                landing.countDown()
            }
            bootstrap.await()
            assertTrue("the choice lands", chosen.await())
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertFalse("startup opened an account of its own", THIRD in opened)
        }
    }

    @Test
    fun aNativeUnlinkReceiptDoesNotReplaceThePendingChoice() {
        val landing = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        withHeldStart(
            listOf(account(), account(THIRD), account(OTHER)),
            onRuntimeStart = { stored ->
                stored.replaceAll { if (it.label == SELF) it.copy(signedOut = true, unlinked = true) else it }
            },
            onRows = {
                opened += it
                if (it == OTHER) landing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
            prepare = { it.appState.wipeWhenUnlinked = false },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val choice = async { select(fixture, OTHER) }
            try {
                awaitMeanwhile("the explicit profile's projection is held") { OTHER in opened }
                fixture.emitRuntimeEvent(MarmotEventFfi.DeviceUnlinked(SELF, SELF))
                fixture.allowRuntimeStart()
                awaitMeanwhile("the device-unlinked receipt was handled") {
                    fixture.appState.toast?.unlinkedAccount == SELF
                }
                assertEquals(SELF, fixture.appState.activeAccountRef)
                assertFalse("the fallback has no projection", THIRD in opened)
            } finally {
                landing.countDown()
            }
            bootstrap.await()
            assertTrue("the explicit choice landed", choice.await())
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertFalse("no fallback was opened", THIRD in opened)
        }
    }

    /** A setup chosen before start signs the open account out stays open, and startup opens no account over it. */
    @Test
    fun aSetupChosenBeforeNativeStartSignsTheOpenAccountOutStaysOpen() {
        val opened = CopyOnWriteArrayList<String>()
        withHeldStart(
            listOf(account(), account(OTHER), account(SETUP_TEST_ACCOUNT)),
            onRuntimeStart = { it.signOut(SELF) },
            onRows = { opened += it },
            onboarding = ::unfinishedSetup,
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            val setup = openSetup(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertSame("the chosen setup is still open", setup, fixture.appState.accountSetup.controller)
            assertFalse("startup opened an account of its own", OTHER in opened)
            assertFalse(SELF in memory)
            assertTrue(fixture.appState.bootstrapCompleted)
            assertLaterShowsTheSavedProfiles(fixture)
        }
    }

    /** A setup chosen while startup opens the next account is where startup ends, not an error. */
    @Test
    fun aSetupChosenWhileStartupLeavesASignedOutAccountStaysOpen() {
        var choose: (() -> Unit)? = null
        val chosen = CompletableDeferred<Deferred<Boolean>>()
        withHeldStart(
            listOf(account(), account(OTHER), account(SETUP_TEST_ACCOUNT)),
            onRuntimeStart = { it.signOut(SELF) },
            onRows = { if (it == OTHER) choose?.invoke() },
            onboarding = {
                // The setup opens only after the replaced selection has ended, so startup must wait for it.
                if (chosen.isCompleted) Thread.sleep(SETTLE_MS)
                unfinishedSetup(it)
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            choose = {
                if (!chosen.isCompleted) {
                    val before = fixture.appState.accountSwitchHandoff.capture()
                    chosen.complete(async { select(fixture, SETUP_TEST_ACCOUNT) })
                    blockWhile { fixture.appState.accountSwitchHandoff.isCurrent(before) }
                }
            }
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue("the choice was made while startup opened another account", chosen.isCompleted)
            withTimeoutOrNull(TIMEOUT_MS) { chosen.await().await() }
            assertEquals(
                SETUP_TEST_ACCOUNT,
                fixture.appState.accountSetup.controller
                    ?.account,
            )
            assertTrue("startup ends without an error", fixture.appState.bootstrapCompleted)
            assertLaterShowsTheSavedProfiles(fixture)
        }
    }

    /** The retry never opens the account, so it cannot tell from its own run that the chats were shown. */
    @Test
    fun anAccountSignedOutByAFailedNativeStartLeavesNothingInMemoryAfterRetry() {
        val starts = AtomicInteger()
        withHeldStart(
            listOf(account()),
            onRuntimeStart = {
                it.signOut(SELF)
                if (starts.incrementAndGet() == 1) error("synthetic start failure")
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            fixture.retryBootstrap()
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
            assertFalse(SELF in memory)
        }
    }

    /** The successor's published caches also belong to a profile Retry may have to leave. */
    @Test
    fun aSuccessorSignedOutAfterFailedStartupLeavesNothingInMemoryOnRetry() {
        val settingsRead = CountDownLatch(1)
        val failSettingsRead = CountDownLatch(1)
        val failOnce = AtomicBoolean(true)
        lateinit var stored: MutableList<AccountSummaryFfi>
        lateinit var state: WhiteNoiseAppState
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = {
                stored = it
                it.signOut(SELF)
            },
            onNotificationSettings = { label ->
                if (label == OTHER && state.activeAccountRef == OTHER && failOnce.compareAndSet(true, false)) {
                    settingsRead.countDown()
                    check(failSettingsRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    throw CancellationException("startup interrupted after successor publication")
                }
            },
            prepare = { state = it.appState },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val previousMemory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            val successorMemory =
                try {
                    awaitMeanwhile("the successor has reached post-publication work") { settingsRead.count == 0L }
                    assertEquals(OTHER, state.activeAccountRef)
                    assertFalse("startup released the previous account's memory", SELF in previousMemory)
                    fixture.onMain {
                        ScopedSet<String>(state.accountScopedCaches, "opened successor chats", 1).apply { add(OTHER) }
                    }
                } finally {
                    failSettingsRead.countDown()
                }
            assertTrue(runCatching { bootstrap.await() }.exceptionOrNull() is CancellationException)
            assertTrue(state.phase is AppPhase.Failed)
            assertTrue("the successor's chat cache is populated before Retry", OTHER in successorMemory)
            stored.signOut(OTHER)

            fixture.retryBootstrap()

            assertEquals(AppPhase.Onboarding, state.phase)
            assertNull(state.activeAccountRef)
            assertFalse("Retry releases the successor's cached chats", OTHER in successorMemory)
        }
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
                    blockWhile { handoff.isCurrent(before) }
                }
            }
            fixture.allowRuntimeStart()
            bootstrap.await()
            val phaseAfterStartup = fixture.appState.phase
            assertTrue("the choice was made while startup opened another account", chosen.isCompleted)
            // Finished before any check that can fail: the pending choice would keep a failed test from ending.
            assertEquals("the choice lands", true, withTimeoutOrNull(TIMEOUT_MS) { chosen.await().await() })
            assertEquals("startup ends without an error", AppPhase.Ready, phaseAfterStartup)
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

    /** An open setup is drawn above every phase, so it must not stay when a failed start closes its runtime. */
    @Test
    fun aFailedNativeStartReplacesAnotherAccountsOpenSetup() {
        val starts = AtomicInteger()
        withHeldStart(
            listOf(account(), account(SETUP_TEST_ACCOUNT)),
            onRuntimeStart = { _ -> if (starts.incrementAndGet() == 1) error("synthetic start failure") },
            onboarding = ::unfinishedSetup,
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            openSetup(fixture)
            fixture.allowRuntimeStart()
            assertTheErrorReplacesTheSetup(fixture, bootstrap)
        }
    }

    /** The sign-up form is drawn above every phase as well, and stays gone when Retry starts. */
    @Test
    fun aFailedNativeStartReplacesTheOpenSignUpForm() {
        val starts = AtomicInteger()
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { _ -> if (starts.incrementAndGet() == 1) error("synthetic start failure") },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.onMain { fixture.appState.beginProfileSignUp() }
            assertTrue("the form is open", fixture.appState.profileSignUpForPresentation != null)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            assertNull(fixture.appState.profileSignUpForPresentation)

            fixture.onMain { fixture.appState.retryBootstrap() }
            assertNull(fixture.appState.profileSignUpForPresentation)
            awaitPhase(fixture, AppPhase.Ready)
            assertNull(fixture.appState.profileSignUpForPresentation)
        }
    }

    @Test
    fun aCommittedSignUpBeforeStartupFailureSurvivesRetryAndAllowsTheNextForm() =
        runBlocking {
            val starts = AtomicInteger()
            val created = CopyOnWriteArrayList<String>()
            val qualified = CopyOnWriteArrayList<String>()
            val stored = CopyOnWriteArrayList(listOf(account()))
            val committed = CountDownLatch(1)
            val returnReceipt = CountDownLatch(1)
            NotificationBootstrapTestFixture(
                context = context,
                accounts = stored,
                initiallyBlockRuntimeStartSynchronously = true,
                emitStartupNotification = false,
                onRuntimeStart = { if (starts.incrementAndGet() == 1) error("synthetic start failure") },
            ).use { fixture ->
                fixture.readAttachmentPolicy = { qualified += it }
                fixture.createNamedIdentity = {
                    val label = if (created.isEmpty()) OTHER else THIRD
                    account(label).also { account ->
                        created += label
                        stored += account
                        if (label == OTHER) {
                            committed.countDown()
                            check(returnReceipt.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                        }
                    }
                }
                val bootstrap = async { fixture.bootstrap() }
                val first = holdCommittedReceiptAcrossStartFailure(fixture, committed, returnReceipt)
                bootstrap.await()
                fixture.onMain {
                    withTimeout(TIMEOUT_MS) { while (first.stage != SignUpStage.OwnerChanged) delay(1L) }
                }
                assertTrue(fixture.appState.phase is AppPhase.Failed)
                assertFalse("the retired client never qualified the receipt", OTHER in qualified)

                fixture.useFreshNativeOnRetry()
                fixture.retryBootstrap()
                assertNotSame(fixture.marmot, fixture.appState.marmotOrNull())
                assertTrue("Retry found the committed identity", fixture.appState.accounts.any { it.label == OTHER })
                fixture.onMain { first.submit(SignUpProfileDraft("Stale", "")) }
                dismissNewProfileForm(fixture)
                assertEquals(listOf(OTHER), created)

                val second = submitProfileForm(fixture, "Second")
                fixture.onMain {
                    withTimeout(TIMEOUT_MS) { while (second.stage.busy) delay(1L) }
                    assertEquals(SignUpStage.Complete, second.stage)
                }
                assertEquals(listOf(OTHER, THIRD), created)
                assertEquals(THIRD, fixture.appState.activeAccountRef)
                assertTrue(fixture.appState.accounts.any { it.label == OTHER })
            }
        }

    /** Back on a new form only discards the draft while the old receipt awaits reconciliation. */
    private suspend fun dismissNewProfileForm(fixture: NotificationBootstrapTestFixture) {
        fixture.onMain {
            val labels = fixture.appState.accounts.map { it.label }
            fixture.appState.beginProfileSignUp()
            val form = checkNotNull(fixture.appState.profileSignUpForPresentation)
            form.stageDraft(SignUpProfileDraft("Unsubmitted", ""))
            assertTrue("Back closes a fresh form", fixture.appState.dismissProfileSignUp())
            assertNull(fixture.appState.profileSignUpForPresentation)
            assertEquals(labels, fixture.appState.accounts.map { it.label })
        }
    }

    /** Keeps old-runtime closure waiting on native creation until start has failed. */
    private suspend fun holdCommittedReceiptAcrossStartFailure(
        fixture: NotificationBootstrapTestFixture,
        committed: CountDownLatch,
        returnReceipt: CountDownLatch,
    ) = try {
        awaitPhase(fixture, AppPhase.Ready)
        val form = submitProfileForm(fixture, "First")
        awaitMeanwhile("creation committed while it still owns the lifetime") { committed.count == 0L }
        fixture.allowRuntimeStart()
        awaitMeanwhile("native start returned a failure") { fixture.appState.nativeStart.hasReturned() }
        assertTrue(
            "native start failed before receipt release",
            fixture.appState.nativeStart
                .result()
                .isFailure,
        )
        form
    } finally {
        fixture.allowRuntimeStart()
        returnReceipt.countDown()
    }

    /** Submits the real form on the app's dispatcher. */
    private suspend fun submitProfileForm(
        fixture: NotificationBootstrapTestFixture,
        name: String,
    ) = fixture.onMain {
        fixture.appState.beginProfileSignUp()
        checkNotNull(fixture.appState.profileSignUpForPresentation).also { it.submit(SignUpProfileDraft(name, "")) }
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
            assertTrue(fixture.appState.accountSetup.blockedUntilRetry)
            fixture.bootstrap()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertFalse(fixture.appState.accountSetup.blockedUntilRetry)
            fixture.onMain { withTimeoutOrNull(TIMEOUT_MS) { while (blockListOpens.get() < 2) delay(1L) } }
            assertEquals("the kept chats subscribe again", 2, blockListOpens.get())
        }
    }

    /** The account picker's read discards the one startup made, which must not decide what stays open. */
    @Test
    fun anAccountSignedOutDuringNativeStartIsLeftWhileTheAccountPickerReads() {
        val reads = AtomicInteger()
        val startupRead = CountDownLatch(1)
        val pickerRead = CountDownLatch(1)
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { it.signOut(SELF) },
            onAccountsAfterStart = {
                when (reads.incrementAndGet()) {
                    1 -> startupRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    2 -> pickerRead.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val memory = memoryOfTheOpenChats(fixture)
            fixture.allowRuntimeStart()
            awaitMeanwhile("startup reads the accounts") { reads.get() == 1 }
            val picker = async { fixture.onMain { fixture.appState.refreshAccounts() } }
            awaitMeanwhile("the picker reads the accounts") { reads.get() == 2 }
            startupRead.countDown()
            bootstrap.await()
            assertNull(fixture.appState.activeAccountRef)
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
            assertFalse(SELF in memory)
            pickerRead.countDown()
            picker.await()
            assertNull(fixture.appState.activeAccountRef)
        }
    }

    /** The device-wide Amber preference of an older install says nothing about which account it signs for. */
    @Test
    fun aRemotePairingWithOnlyALegacyAmberPreferenceWaitsForNativeStart() =
        withHeldStart(
            listOf(account(external = true)),
            onNip46Resume = { true },
            prepare = {
                context.installSigner(Nip55.AMBER_PACKAGE, AMBER_CERT)
                context
                    .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
                    .edit()
                    .putString(Nip55.PREFS_KEY_PACKAGE, Nip55.AMBER_PACKAGE)
                    .commit()
            },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            assertEquals(0, fixture.signerRegistrationCalls.get())
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals("no Amber replaces the remote signer", 0, fixture.signerRegistrationCalls.get())
        }

    /** An unavailable pre-start pairing is ambiguous even with a recorded Amber binding. */
    @Test
    fun aPersistedRemotePairingOverridesAnAccountBoundToAmber() {
        val restoredByStart = AtomicBoolean(false)
        val preStartResumeAttempts = AtomicInteger()
        withHeldStart(
            listOf(account(), account(OTHER, external = true)),
            onRuntimeStart = { restoredByStart.set(true) },
            onNip46Resume = { account ->
                val restored = restoredByStart.get()
                if (!restored) preStartResumeAttempts.incrementAndGet()
                account == OTHER && restored
            },
            prepare = { recordAmber(OTHER) },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            assertEquals(0, preStartResumeAttempts.get())
            assertEquals(0, fixture.signerRegistrationCalls.get())
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(SELF, fixture.appState.activeAccountRef)
            assertTrue(fixture.appState.isRememberedRemoteSignerAccount(OTHER))
            assertEquals("no Amber replaces the remote signer", 0, fixture.signerRegistrationCalls.get())
        }
    }

    /** A non-Amber NIP-55 package bound to an external account stays on the post-start path. */
    @Test
    fun aNonAmberNip55SignerBindingWaitsForNativeStart() =
        withHeldStart(
            listOf(account(external = true)),
            prepare = {
                context
                    .getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)
                    .edit()
                    .putString("${Nip55.PREFS_KEY_PACKAGE_PREFIX}$SELF", "com.example.other.signer")
                    .commit()
            },
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            assertEquals(0, fixture.signerRegistrationCalls.get())
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }

    /** An account that cannot sign here may still have a remote pairing that only native start restores. */
    @Test
    fun aSecondaryReadOnlyAccountWaitsForNativeStart() =
        withHeldStart(
            listOf(account(), AccountSummaryFfi(OTHER, OTHER, false, false, false, false, false)),
        ) { fixture, bootstrap ->
            assertStaysLoading(fixture)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }

    /** A start that fails closes the runtime, but its listed accounts keep their Friends on Marmot checks. */
    @Test
    fun aFailedNativeStartKeepsSavedFriendsOnMarmotChecks() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val starts = AtomicInteger()
        val requests = FriendsOnMarmotRequests(context)
        val scope = sha256Hex("follow-availability\u0000$SELF\u0000$SELF")
        val receipt = FriendsOnMarmotRequest.new()
        val workManager = WorkManager.getInstance(context)
        val scheduled = {
            workManager
                .getWorkInfosForUniqueWork(FriendsOnMarmotWorker.workName(scope, receipt.token))
                .get()
                .map { it.state }
        }
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { _ -> if (starts.incrementAndGet() == 1) error("synthetic start failure") },
            prepare = {
                runBlocking {
                    requests.write(scope, receipt)
                    FriendsOnMarmotWorker.enqueue(workManager, scope, receipt.token)
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            fixture.onMain { delay(SETTLE_MS) }
            assertEquals(receipt.token, requests.read(scope)?.pendingToken)
            assertEquals(listOf(WorkInfo.State.ENQUEUED), scheduled())
            fixture.retryBootstrap()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(receipt.token, requests.read(scope)?.pendingToken)
            assertEquals(listOf(WorkInfo.State.ENQUEUED), scheduled())
        }
    }

    /** "Later" still reading the accounts when startup fails must leave the error and Retry on screen. */
    @Test
    fun laterFinishingAfterStartupFailedKeepsTheError() {
        val hold = AtomicBoolean()
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        withHeldStart(
            listOf(account(), account(SETUP_TEST_ACCOUNT)),
            onboarding = ::unfinishedSetup,
            onAccountsRead = {
                if (hold.compareAndSet(true, false)) {
                    reading.countDown()
                    release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            },
            prepare = { failTheFirstStepBehindNativeStart(it) },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            openSetup(fixture)
            hold.set(true)
            val later = async { runCatching { fixture.onMain { fixture.appState.accountSetup.later() } } }
            awaitMeanwhile("Later reads the accounts") { reading.count == 0L }
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            release.countDown()
            later.await()
            assertTrue("the error and Retry stay", fixture.appState.phase is AppPhase.Failed)
            fixture.retryBootstrap()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }
    }

    /** Erase All App Data wipes the inactive account first, which must wait for native start as well. */
    @Test
    fun erasingEveryAccountWaitsForNativeStart() {
        val wiped = CopyOnWriteArrayList<String>()
        withHeldStart(listOf(account(), account(OTHER)), onWipe = { wiped.add(it) }) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            val erase = async { fixture.onMain { fixture.appState.eraseEveryAccount() } }
            delay(SETTLE_MS)
            assertEquals("no native wipe runs during native start", emptyList<String>(), wiped.toList())
            fixture.allowRuntimeStart()
            withTimeout(TIMEOUT_MS) { erase.await() }
            bootstrap.await()
            assertEquals(listOf(OTHER, SELF), wiped.toList())
        }
    }

    /** The old list can still be closing when Retry has a new runtime, which must get its own subscription. */
    @Test
    fun aBlockListStillClosingDoesNotKeepTheNewRuntimeFromSubscribing() {
        val starts = AtomicInteger()
        val opens = AtomicInteger()
        val closed = CountDownLatch(1)
        withHeldStart(
            listOf(account()),
            onRuntimeStart = { _ -> if (starts.incrementAndGet() == 1) error("synthetic start failure") },
            prepare = {
                it.appState.liveSubscriptionOverrides.blockList = { _ ->
                    if (opens.incrementAndGet() == 1) {
                        object : BlockListSubscriptionInterface by endedBlockList(), AutoCloseable {
                            override fun close() {
                                closed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            }
                        }
                    } else {
                        endedBlockList()
                    }
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.onMain { fixture.appState.bindBlockListMirror(SELF) }
            fixture.allowRuntimeStart()
            bootstrap.await()
            fixture.retryBootstrap()
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            awaitMeanwhile("the new runtime subscribes") { opens.get() == 2 }
            closed.countDown()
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

    /**
     * A wipe that waited for a failing start starts the notification listener again before the failed runtime is
     * closed. Retry can only run start once that listener is gone.
     */
    @Test
    fun retryWorksAfterAnAccountIsWipedDuringAFailingNativeStart() = retryAfterAWipeDuringAFailingStart(wiped = true)

    /** A wipe MarmotKit could not finish keeps the account and starts the listener again as well. */
    @Test
    fun retryWorksAfterAWipeIsUndoneDuringAFailingNativeStart() = retryAfterAWipeDuringAFailingStart(wiped = false)

    private fun retryAfterAWipeDuringAFailingStart(wiped: Boolean) {
        val starts = AtomicInteger()
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { _ -> if (starts.incrementAndGet() == 1) error("synthetic start failure") },
            wipeCompletes = wiped,
        ) { fixture, bootstrap ->
            val appState = fixture.appState
            awaitPhase(fixture, AppPhase.Ready)
            val wipe = async { fixture.onMain { appState.signOutAndWipeActiveAccount() } }
            delay(SETTLE_MS)
            assertFalse("the wipe waits for native start", wipe.isCompleted)
            fixture.allowRuntimeStart()
            assertEquals(wiped, withTimeout(TIMEOUT_MS) { wipe.await() }?.native?.localCleanup?.completed)
            bootstrap.await()
            assertTrue(appState.phase is AppPhase.Failed)
            fixture.retryBootstrap()
            assertEquals("Retry starts MarmotKit again", 2, fixture.runtimeStartCalls.get())
            assertEquals(AppPhase.Ready, appState.phase)
            assertEquals(if (wiped) OTHER else SELF, appState.activeAccountRef)
        }
    }

    /** Once start has returned, the listener runs in the same job, so a later startup failure must end it too. */
    @Test
    fun retryWorksAfterAStepBehindNativeStartFails() {
        val logReads = AtomicInteger()
        withHeldStart(
            listOf(account()),
            prepare = { failTheFirstStepBehindNativeStart(it, logReads) },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertEquals("the step ran", 1, logReads.get())
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            fixture.retryBootstrap()
            assertEquals("Retry starts MarmotKit again", 2, fixture.runtimeStartCalls.get())
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }
    }

    /** The runtime closes then too, and with it another account's setup that was opened meanwhile. */
    @Test
    fun aFailedStepBehindNativeStartReplacesAnotherAccountsOpenSetup() =
        withHeldStart(
            listOf(account(), account(SETUP_TEST_ACCOUNT)),
            onboarding = ::unfinishedSetup,
            prepare = { failTheFirstStepBehindNativeStart(it) },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            openSetup(fixture)
            fixture.allowRuntimeStart()
            assertTheErrorReplacesTheSetup(fixture, bootstrap)
        }

    /** Here the runtime stays open, so only startup can keep a setup that is still being read off the error. */
    @Test
    fun aSetupStillOpeningWhenStartupFailsDoesNotCoverTheError() = openingWhileStartupFails(SETUP_TEST_ACCOUNT)

    /** The same for an account whose chats would open. */
    @Test
    fun chatsStillOpeningWhenStartupFailsDoNotCoverTheError() = openingWhileStartupFails(OTHER)

    /** A recorded wipe that cannot finish keeps the account closed, and its error waits for native start. */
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
                assertStaysLoading(fixture)
                fixture.allowRuntimeStart()
                bootstrap.await()
                assertTrue("the wipe's error follows native start", fixture.appState.phase is AppPhase.Failed)
                assertTrue(draft.isFile)
            }
        } finally {
            assertTrue(directory.setWritable(true))
        }
    }

    /** A timeout error cleared when pending setup mounts must not reappear on Later when no account is active. */
    @Test
    fun laterAfterSlowStartupTimeoutReturnsToOnboarding() =
        withHeldStart(
            listOf(account(SETUP_TEST_ACCOUNT)),
            onboarding = ::unfinishedSetup,
        ) { fixture, bootstrap ->
            fixture.bootstrapActionableTimeoutMillis = 1L
            fixture.bootstrap()
            assertTrue("startup timed out while native start was held", fixture.appState.phase is AppPhase.Failed)
            fixture.allowRuntimeStart()
            bootstrap.await()
            withTimeout(TIMEOUT_MS) {
                while (
                    !fixture.onMain {
                        fixture.appState.accountSetup.controller != null && fixture.appState.bootstrapCompleted
                    }
                ) {
                    delay(1L)
                }
            }
            fixture.onMain { fixture.appState.accountSetup.later() }
            assertEquals(AppPhase.Onboarding, fixture.appState.phase)
        }

    /** After a slow startup retry times out and opens setup with another account active, Later returns Ready. */
    @Test
    fun laterAfterSlowStartupTimeoutWithAnotherActiveAccountReturnsToReady() {
        val starts = AtomicInteger()
        val holdSecondStart = CountDownLatch(1)
        val releaseSecondStart = CountDownLatch(1)
        val blockRows = AtomicBoolean(false)
        withHeldStart(
            listOf(account(), account(SETUP_TEST_ACCOUNT)),
            onboarding = ::unfinishedSetup,
            onRows = {
                if (blockRows.get()) releaseSecondStart.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
            onRuntimeStart = { _ ->
                when (starts.incrementAndGet()) {
                    1 -> error("synthetic start failure")
                    2 -> {
                        holdSecondStart.countDown()
                        releaseSecondStart.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }
                }
            },
        ) { fixture, bootstrap ->
            awaitPhase(fixture, AppPhase.Ready)
            fixture.allowRuntimeStart()
            bootstrap.await()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            assertEquals(SELF, fixture.appState.activeAccountRef)
            blockRows.set(true)
            fixture.bootstrapActionableTimeoutMillis = 1L
            fixture.retryBootstrap()
            fixture.runWithMainLooperPumping {
                awaitMeanwhile("retry reaches second native start") { holdSecondStart.count == 0L }
            }
            assertTrue("slow retry timed out while SELF stayed active", fixture.appState.phase is AppPhase.Failed)
            withTimeout(TIMEOUT_MS) {
                while (!fixture.onMain { fixture.appState.marmotOrNull() != null }) delay(1L)
            }
            select(fixture, SETUP_TEST_ACCOUNT)
            withTimeout(TIMEOUT_MS) {
                while (!fixture.onMain { fixture.appState.accountSetup.controller != null }) delay(1L)
            }
            blockRows.set(false)
            releaseSecondStart.countDown()
            withTimeout(TIMEOUT_MS) {
                while (!fixture.onMain { fixture.appState.bootstrapCompleted }) delay(1L)
            }
            fixture.onMain { fixture.appState.accountSetup.later() }
            assertEquals(AppPhase.Ready, fixture.appState.phase)
            assertEquals(SELF, fixture.appState.activeAccountRef)
        }
    }
}
