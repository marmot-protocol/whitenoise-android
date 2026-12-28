package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.ui.account.ProfileSwitcherSelection
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Exercises the profile picker's publication and automatic wipe while native startup changes the account list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ProfileSwitcherDuringNativeStartTest : StoredChatsBeforeNativeStartTestBase() {
    /** A picker read already in flight cannot override eligibility from startup's accepted inventory. */
    @Test
    fun aPickerProjectionCannotOpenAProfileWithAnUnavailableSetupRead() {
        val readingRows = CountDownLatch(1)
        val releaseRows = CountDownLatch(1)
        val started = AtomicBoolean()
        val activated = AtomicInteger()
        val picker = ProfileSwitcherSelection()
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { started.set(true) },
            onboarding = { label ->
                check(label != OTHER || !started.get()) { "synthetic unavailable setup read" }
                null
            },
            onRows = { label ->
                if (label == OTHER) {
                    readingRows.countDown()
                    check(releaseRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                }
            },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                val appState = fixture.appState
                try {
                    awaitPhase(fixture, AppPhase.Ready)
                    picker.select(appState, OTHER) { activated.incrementAndGet() }
                    awaitMeanwhile("the picker still holds the target rows") { readingRows.count == 0L }
                    fixture.allowRuntimeStart()
                    awaitMeanwhile("startup accepted its inventory before releasing the rows") {
                        !appState.nativeStart.openedStoredChats
                    }
                    val target = appState.accounts.single { it.label == OTHER }
                    assertFalse(
                        "the accepted read excludes the picker target",
                        appState.accountSetup.eligible(target),
                    )
                    assertEquals(OTHER, picker.pendingLabel)
                } finally {
                    releaseRows.countDown()
                }
                bootstrap.await()
                awaitMeanwhile("the picker selection has settled") { picker.pendingLabel == null }
                assertEquals("the ineligible picker target never publishes", 0, activated.get())
                assertEquals(SELF, appState.activeAccountRef)
            }
        }
    }

    /** A local projection must not open the profile that native start just unlinked. */
    @Test
    fun aPickerTargetUnlinkedByNativeStartNeverPublishes() {
        val readingRows = CountDownLatch(1)
        val releaseRows = CountDownLatch(1)
        val rowsReleased = CountDownLatch(1)
        val inventoryReads = AtomicInteger()
        val releaseInventory = CountDownLatch(1)
        val activated = AtomicInteger()
        val picker = ProfileSwitcherSelection()
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { stored ->
                stored.replaceAll { if (it.label == OTHER) it.copy(signedOut = true, unlinked = true) else it }
            },
            onRows = { account ->
                if (account == OTHER) {
                    readingRows.countDown()
                    releaseRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    rowsReleased.countDown()
                }
            },
            onAccountsAfterStart = {
                inventoryReads.incrementAndGet()
                releaseInventory.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
        ) { fixture, bootstrap ->
            // The picker mutation owns its cleanup independently of bootstrap.
            fixture.runOnMainLooperPumping {
                try {
                    awaitPhase(fixture, AppPhase.Ready)
                    picker.select(fixture.appState, OTHER) { activated.incrementAndGet() }
                    awaitMeanwhile("the picker is reading its target's rows") { readingRows.count == 0L }
                    fixture.allowRuntimeStart()
                    awaitMeanwhile("startup is reading the new inventory") { inventoryReads.get() >= 1 }
                    releaseRows.countDown()
                    awaitMeanwhile("the picker rows return before the inventory") { rowsReleased.count == 0L }
                    assertEquals("no target was published using the stored list", 0, activated.get())
                    assertEquals(OTHER, picker.pendingLabel)
                    assertEquals(SELF, fixture.appState.activeAccountRef)
                    assertEquals(
                        SELF,
                        fixture.appState.preferences.getString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, null),
                    )
                } finally {
                    releaseRows.countDown()
                    releaseInventory.countDown()
                }
                bootstrap.await()
                awaitMeanwhile("the rejected selection is retired") { picker.pendingLabel == null }
                assertEquals(SELF, fixture.appState.activeAccountRef)
                assertEquals(0, activated.get())
            }
        }
    }

    /** The picker waits its turn before requesting a fresh inventory, so the two reads can both settle. */
    @Test
    fun postStartInventoryReadersDoNotSupersedeEachOther() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        withHeldStart(
            listOf(account(), account(OTHER)),
            onAccountsAfterStart = {
                reading.countDown()
                release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                awaitPhase(fixture, AppPhase.Ready)
                fixture.allowRuntimeStart()
                coroutineScope {
                    try {
                        awaitMeanwhile("startup holds the first inventory read") { reading.count == 0L }
                        val appState = fixture.appState
                        val generation = appState.accountListLifetime.capture()
                        // Undispatched runs the caller up to its first suspension on Main.
                        val pickerRead =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                appState.refreshUntilAccountSnapshotAccepted()
                            }
                        assertEquals(
                            "a queued reader does not invalidate the first one",
                            generation,
                            appState.accountListLifetime.capture(),
                        )
                        release.countDown()
                        pickerRead.await()
                    } finally {
                        release.countDown()
                    }
                }
                bootstrap.await()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
            }
        }
    }

    /** A picker waiting on failed native start leaves the runtime and diagnostic for bootstrap to handle. */
    @Test
    fun failedNativeStartRemainsBootstrapsFailureDuringPickerPublication() {
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { error("synthetic start failure") },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                awaitPhase(fixture, AppPhase.Ready)
                val appState = fixture.appState
                val publication = checkNotNull(appState.storedStartupSwitchPublication(OTHER))
                appState.withAccountLifetime {
                    fixture.allowRuntimeStart()
                    awaitMeanwhile("native start returns a failure") { appState.nativeStart.hasReturned() }
                    coroutineScope {
                        val generation = appState.accountSwitchHandoff.capture()
                        val decision = async(start = CoroutineStart.UNDISPATCHED) { publication.prepare(generation) }
                        assertTrue("the picker declines without waiting to close the runtime", decision.isCompleted)
                        assertFalse(decision.await())
                    }
                }
                bootstrap.await()
                val error = (appState.phase as AppPhase.Failed).error
                assertTrue("bootstrap reports the native start stage", "stage=RUNTIME_START" in error.report)
                assertEquals(SELF, appState.activeAccountRef)
            }
        }
    }

    /** Every startup waiter must see the native failure after the first waiter retires the client. */
    @Test
    fun concurrentStartupFinishersKeepTheNativeFailureAfterCleanup() {
        val injectedFailure = IllegalStateException("synthetic start failure")
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { throw injectedFailure },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                awaitPhase(fixture, AppPhase.Ready)
                val appState = fixture.appState
                coroutineScope {
                    val waiters =
                        appState.withAccountLifetime {
                            val waiters =
                                List(2) {
                                    async(start = CoroutineStart.UNDISPATCHED) {
                                        runCatching { appState.finishNativeStart() }
                                    }
                                }
                            assertTrue("both finishers are waiting for native start", waiters.none { it.isCompleted })
                            fixture.allowRuntimeStart()
                            awaitMeanwhile("native start returns its failure") { appState.nativeStart.hasReturned() }
                            waiters
                        }
                    val failures = waiters.map { it.await().exceptionOrNull() }
                    bootstrap.await()
                    assertTrue(
                        "both finishers retain native start attribution",
                        failures.all { it is BootstrapStageFailure },
                    )
                    failures.forEach { assertSame(injectedFailure, it?.cause) }
                    val lateFailure = runCatching { appState.finishNativeStart() }.exceptionOrNull()
                    assertTrue("a late finisher retains native start attribution", lateFailure is BootstrapStageFailure)
                    assertSame(injectedFailure, lateFailure?.cause)
                }
            }
        }
    }

    /** A wipe for the ended profile waits for the admitted picker choice to publish. */
    @Test
    fun automaticUnlinkWipePreservesTheAdmittedPickerChoice() {
        val releaseRows = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        val wiped = CopyOnWriteArrayList<String>()
        val activated = AtomicInteger()
        val activationsAtWipe = AtomicInteger()
        val picker = ProfileSwitcherSelection()
        withHeldStart(
            listOf(account(), account(THIRD), account(OTHER)),
            onRuntimeStart = { stored ->
                stored.replaceAll { if (it.label == SELF) it.copy(signedOut = true, unlinked = true) else it }
            },
            onRows = {
                opened += it
                if (it == OTHER) releaseRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            },
            onWipe = {
                activationsAtWipe.set(activated.get())
                wiped += it
            },
            prepare = { it.appState.wipeWhenUnlinked = true },
        ) { fixture, bootstrap ->
            // The automatic wipe can continue on the mutation scope after bootstrap.
            fixture.runOnMainLooperPumping {
                try {
                    awaitPhase(fixture, AppPhase.Ready)
                    picker.select(fixture.appState, OTHER) { activated.incrementAndGet() }
                    awaitMeanwhile("the explicit profile's projection is held") { OTHER in opened }
                    fixture.emitRuntimeEvent(MarmotEventFfi.DeviceUnlinked(SELF, SELF))
                    fixture.allowRuntimeStart()
                    awaitMeanwhile("the open account ends while the explicit rows are held") {
                        fixture.appState.endedStartupChatsHidden || fixture.appState.wipeInProgress
                    }
                    assertFalse("automatic wipe does not claim the picker transition", fixture.appState.wipeInProgress)
                    assertTrue("native deletion waits for the choice to publish", wiped.isEmpty())
                } finally {
                    releaseRows.countDown()
                }
                bootstrap.await()
                awaitMeanwhile("the old copy is wiped after the choice lands") {
                    SELF in wiped &&
                        fixture.appState.accounts.none { it.label == SELF } &&
                        !fixture.appState.wipeInProgress
                }
                assertEquals(1, activated.get())
                assertEquals(1, activationsAtWipe.get())
                assertEquals(OTHER, fixture.appState.activeAccountRef)
                assertFalse("no fallback was opened", THIRD in opened)
            }
        }
    }
}
