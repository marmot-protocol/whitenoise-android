package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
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

/** Covers account activations that bypass the ordinary switch and inventory reads owned by a switch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class DirectAccountActivationDuringNativeStartTest : StoredChatsBeforeNativeStartTestBase() {
    /** A local sign-out remains complete when its chosen successor can no longer be opened. */
    @Test
    fun signOutDoesNotPublishASuccessorWithAnUnavailableSetupRead() {
        directActivationCannotPublishAnIneligibleTarget(remaining = null) { appState, _ ->
            assertEquals(SignOutCompletion.Complete, appState.signOutActiveAccount())
        }
    }

    /** A recovered import receipt cannot activate a profile whose setup is no longer readable. */
    @Test
    fun importDoesNotPublishAProfileWithAnUnavailableSetupRead() {
        directActivationCannotPublishAnIneligibleTarget(remaining = SELF) { appState, target ->
            appState.activateImportedIdentity(target, appState.marmotOrNull(), appState.runtimeGeneration)
        }
    }

    private fun directActivationCannotPublishAnIneligibleTarget(
        remaining: String?,
        activate: suspend (WhiteNoiseAppState, AccountSummaryFfi) -> Unit,
    ) {
        val target = account(OTHER)
        val rows = HeldRead()
        val started = AtomicBoolean()
        withHeldStart(
            listOf(account(), target),
            onRuntimeStart = { started.set(true) },
            onboarding = { label ->
                check(label != OTHER || !started.get()) { "synthetic unavailable setup read" }
                null
            },
            onRows = { if (it == OTHER) rows.hold() },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                awaitPhase(fixture, AppPhase.Ready)
                val appState = fixture.appState
                coroutineScope {
                    val choice = async(start = CoroutineStart.UNDISPATCHED) { activate(appState, target) }
                    try {
                        awaitMeanwhile("the direct activation holds the target rows") { rows.entered }
                        assertEquals(remaining, appState.activeAccountRef)
                        fixture.allowRuntimeStart()
                        awaitMeanwhile("startup accepted inventory while the rows are held") {
                            !appState.nativeStart.openedStoredChats
                        }
                        assertFalse(appState.accountSetup.eligible(appState.accounts.single { it.label == OTHER }))
                    } finally {
                        rows.release()
                    }
                    choice.await()
                }
                bootstrap.await()
                assertEquals("the rejected direct activation never publishes", remaining, appState.activeAccountRef)
                assertEquals(remaining, appState.preferences.getString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, null))
            }
        }
    }

    /** Both the refused choice and the display remain recoverable after a failed switch-owned read. */
    @Test
    fun failingSwitchInventoryRefusesTheChoiceAndAllowsRetry() {
        val rows = HeldRead()
        val failNextInventory = AtomicBoolean(true)
        withHeldStart(
            listOf(account(), account(OTHER)),
            onRows = { if (it == OTHER) rows.hold() },
            onAccountsAfterStart = {
                check(!failNextInventory.compareAndSet(true, false)) { "synthetic switch account list failure" }
            },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                awaitPhase(fixture, AppPhase.Ready)
                val appState = fixture.appState
                coroutineScope {
                    val choice =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            runCatchingCancellable { appState.setActiveAccount(OTHER) }
                        }
                    try {
                        awaitMeanwhile("the switch holds the target rows") { rows.entered }
                        // Startup must finish post-start readiness before it reads its own account inventory.
                        appState.auditLogSettingsMutex.withLock {
                            fixture.allowRuntimeStart()
                            awaitMeanwhile("native start returned while startup readiness is held") {
                                appState.nativeStart.hasReturned()
                            }
                            rows.release()
                            val refused = withTimeout(TIMEOUT_MS) { choice.await().getOrNull() }
                            assertEquals("the failed read returns a normal switch refusal", false, refused)
                        }
                        assertEquals(SELF, appState.activeAccountRef)
                    } finally {
                        rows.release()
                    }
                }
                bootstrap.await()
                assertEquals(AppPhase.Ready, appState.phase)
                assertTrue("a second selection is admitted", appState.setActiveAccount(OTHER))
                assertEquals(OTHER, appState.activeAccountRef)
            }
        }
    }

    private class HeldRead {
        private val started = CountDownLatch(1)
        private val finished = CountDownLatch(1)
        val entered: Boolean get() = started.count == 0L

        fun hold() {
            started.countDown()
            check(finished.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "fixture read remained held" }
        }

        fun release() = finished.countDown()
    }
}
