package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.ui.onboarding.SignInStep
import dev.ipf.whitenoise.android.ui.onboarding.signInStepFor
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

    /** Sign-out hands over to an eligible third profile if the first successor cannot be opened. */
    @Test
    fun signOutOpensTheNextEligibleProfileAfterStartupRefusal() {
        directActivationCannotPublishAnIneligibleTarget(remaining = null, nextAfterRefusal = THIRD) { appState, _ ->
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
        nextAfterRefusal: String? = remaining,
        activate: suspend (WhiteNoiseAppState, AccountSummaryFfi) -> Unit,
    ) {
        val target = account(OTHER)
        val rows = HeldRead()
        val started = AtomicBoolean()
        withHeldStart(
            listOfNotNull(account(), target, nextAfterRefusal?.takeUnless { it == remaining }?.let { account(it) }),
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
                assertEquals("the refused target is skipped", nextAfterRefusal, appState.activeAccountRef)
                val rememberedProfile = appState.preferences.getString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, null)
                assertEquals(nextAfterRefusal, rememberedProfile)
            }
        }
    }

    /** Both the refused choice and the display remain recoverable after a failed switch-owned read. */
    @Test
    fun failingSwitchInventoryRefusesTheChoiceAndAllowsRetry() {
        withOneFailingInventoryRead({ setActiveAccount(OTHER) }) { choice ->
            assertFalse("the failed read refuses the switch", choice)
            assertEquals(SELF, activeAccountRef)
            assertTrue("a second selection is admitted", setActiveAccount(OTHER))
        }
    }

    /** Sign-out rereads a transiently unavailable inventory once and can keep its original eligible successor. */
    @Test
    fun signOutCanStillOpenItsSuccessorAfterOneInventoryFailure() {
        withOneFailingInventoryRead({ signOutActiveAccount() }) { result ->
            assertEquals(SignOutCompletion.Complete, result)
            assertEquals("the eligible successor is opened after the failed read", OTHER, activeAccountRef)
            assertEquals(AppPhase.Ready, phase)
        }
    }

    /** The add-profile sheet receives a recovery status when native saved the key but could not open the profile. */
    @Test
    fun legacyImportReportsTheSavedProfileWithoutClaimingItOpened() {
        val identity = "nsec1" + "q".repeat(58)
        withOneFailingInventoryRead({ importIdentity(identity) }, importProfile = true) { result ->
            assertEquals("the previous profile stays open", SELF, activeAccountRef)
            assertTrue("native saved the imported profile", accounts.any { it.label == OTHER })
            assertFalse("saving the profile is not an import failure", result == IdentityImportOutcome.Failed)
            assertFalse(
                "the sheet must not report a completed sign-in",
                signInStepFor(result, identity) == SignInStep.SignedIn,
            )
        }
    }

    private fun <T> withOneFailingInventoryRead(
        activate: suspend WhiteNoiseAppState.() -> T,
        importProfile: Boolean = false,
        verify: suspend WhiteNoiseAppState.(T) -> Unit,
    ) {
        val rows = HeldRead()
        val failNextInventory = AtomicBoolean(true)
        val target = account(OTHER)
        withHeldStart(
            listOfNotNull(account(), target.takeUnless { importProfile }),
            onLegacyIdentityLogin = if (importProfile) { saved -> target.also { saved.add(it) } } else null,
            onRows = { if (it == OTHER) rows.hold() },
            onAccountsAfterStart = {
                check(!failNextInventory.compareAndSet(true, false)) { "synthetic switch account list failure" }
            },
        ) { fixture, bootstrap ->
            fixture.runOnMainLooperPumping {
                awaitPhase(fixture, AppPhase.Ready)
                val appState = fixture.appState
                val result =
                    coroutineScope {
                        val choice = async(start = CoroutineStart.UNDISPATCHED) { appState.activate() }
                        try {
                            awaitMeanwhile("the switch holds the target rows") { rows.entered }
                            // Startup is still finishing readiness, so the switch owns the inventory read.
                            appState.auditLogSettingsMutex.withLock {
                                fixture.allowRuntimeStart()
                                awaitMeanwhile("native start returned while startup readiness is held") {
                                    appState.nativeStart.hasReturned()
                                }
                                rows.release()
                                awaitMeanwhile("the switch consumed the failing inventory read") {
                                    !failNextInventory.get()
                                }
                            }
                            withTimeout(TIMEOUT_MS) { choice.await() }
                        } finally {
                            rows.release()
                        }
                    }
                bootstrap.await()
                appState.verify(result)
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
