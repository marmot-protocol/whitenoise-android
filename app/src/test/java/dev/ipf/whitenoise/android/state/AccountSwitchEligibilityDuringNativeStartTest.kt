package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises setup eligibility when an account activation begins while native start is held. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class AccountSwitchEligibilityDuringNativeStartTest : StoredChatsBeforeNativeStartTestBase() {
    /** Group-invite notification routing uses a full snapshot and cannot open pending setup. */
    @Test
    fun aGroupInviteSwitchCannotPublishAProfileWithAnUnavailableSetupRead() {
        aFullSnapshotSwitchCannotPublishAnIneligibleProfile(openPendingSetup = false)
    }

    /** Staged sharing uses a full snapshot with the ordinary account setup route. */
    @Test
    fun aStagedShareSwitchCannotPublishAProfileWithAnUnavailableSetupRead() {
        aFullSnapshotSwitchCannotPublishAnIneligibleProfile(openPendingSetup = true)
    }

    /** A message notification must recheck setup even though it skips the chat-list projection. */
    @Test
    fun aMessageNotificationSwitchCannotPublishAProfileWithAnUnavailableSetupRead() {
        val readingInventory = CountDownLatch(1)
        val releaseInventory = CountDownLatch(1)
        val admitted = AtomicBoolean()
        val setupReadable = AtomicBoolean(true)
        withHeldStart(
            listOf(account(), account(OTHER)),
            onAccountsAfterStart = {
                readingInventory.countDown()
                check(releaseInventory.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            },
            onboarding = { label ->
                check(label != OTHER || setupReadable.get()) { "synthetic unavailable setup read" }
                null
            },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                val appState = fixture.appState
                try {
                    awaitPhase(fixture, AppPhase.Ready)
                    fixture.allowRuntimeStart()
                    awaitMeanwhile("startup holds the first post-start inventory read") { readingInventory.count == 0L }
                    assertTrue(appState.nativeStart.openedStoredChats)
                    coroutineScope {
                        val choice =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                appState.setActiveAccount(
                                    label = OTHER,
                                    preloadPolicy = AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST,
                                    openPendingSetup = false,
                                    shouldActivate = {
                                        admitted.set(true)
                                        true
                                    },
                                )
                            }
                        try {
                            awaitMeanwhile("the notification switch passed its initial setup check") { admitted.get() }
                            setupReadable.set(false)
                        } finally {
                            releaseInventory.countDown()
                        }
                        assertFalse("the ineligible message notification target never publishes", choice.await())
                    }
                } finally {
                    releaseInventory.countDown()
                }
                bootstrap.await()
                assertFalse(appState.accountSetup.eligible(appState.accounts.single { it.label == OTHER }))
                assertEquals(SELF, appState.activeAccountRef)
                assertEquals(SELF, appState.preferences.getString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, null))
            }
        }
    }

    /** Lets the startup inventory reject the target while the admitted switch's rows are still in flight. */
    private fun aFullSnapshotSwitchCannotPublishAnIneligibleProfile(openPendingSetup: Boolean) {
        val readingRows = CountDownLatch(1)
        val releaseRows = CountDownLatch(1)
        val started = AtomicBoolean()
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
                awaitPhase(fixture, AppPhase.Ready)
                val appState = fixture.appState
                coroutineScope {
                    val choice =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            appState.setActiveAccount(OTHER, openPendingSetup = openPendingSetup)
                        }
                    try {
                        awaitMeanwhile("the switch holds the target rows") { readingRows.count == 0L }
                        fixture.allowRuntimeStart()
                        awaitMeanwhile("startup accepted its inventory before releasing the rows") {
                            !appState.nativeStart.openedStoredChats
                        }
                        val target = appState.accounts.single { it.label == OTHER }
                        assertFalse(
                            "the accepted read excludes the switch target",
                            appState.accountSetup.eligible(target),
                        )
                    } finally {
                        releaseRows.countDown()
                    }
                    assertFalse("the ineligible switch target never publishes", choice.await())
                }
                bootstrap.await()
                assertEquals(SELF, appState.activeAccountRef)
                assertEquals(SELF, appState.preferences.getString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, null))
            }
        }
    }

    /** Startup's own activation also discards its rows if the retained profile needs a new setup read. */
    @Test
    fun startupRestoresAnEligibleSuccessorWhenTheFirstProfilesSetupReadBecomesUnavailable() {
        val readingRows = CountDownLatch(1)
        val releaseRows = CountDownLatch(1)
        val readingInventory = CountDownLatch(1)
        val releaseInventory = CountDownLatch(1)
        val started = AtomicBoolean()
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRuntimeStart = { started.set(true) },
            onboarding = { label ->
                check(label != SELF || !started.get()) { "synthetic unavailable setup read" }
                null
            },
            onRows = { label ->
                if (label == SELF) {
                    readingRows.countDown()
                    check(releaseRows.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                }
            },
            onAccountsAfterStart = {
                readingInventory.countDown()
                check(releaseInventory.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            },
        ) { fixture, bootstrap ->
            try {
                awaitMeanwhile("the first profile's rows are held") { readingRows.count == 0L }
                fixture.allowRuntimeStart()
                awaitMeanwhile("native start returned before the rows") { fixture.appState.nativeStart.hasReturned() }
                releaseRows.countDown()
                awaitMeanwhile("the new account inventory is held") { readingInventory.count == 0L }
                assertEquals(AppPhase.Bootstrapping, fixture.appState.phase)
                assertTrue("the first rows were never published", seededGroupIds(fixture).isNullOrEmpty())
            } finally {
                releaseRows.countDown()
                releaseInventory.countDown()
            }
            bootstrap.await()
            assertEquals(OTHER, fixture.appState.activeAccountRef)
            assertEquals(AppPhase.Ready, fixture.appState.phase)
        }
    }
}
