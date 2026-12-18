package dev.ipf.whitenoise.android.state

import android.app.Application
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.ui.onboarding.onboardingSavedAccounts
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartupProfileRecoveryCoverageTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val blocked = StateRecords.accountSummary("blocked", "ab".repeat(32))
    private val healthy = StateRecords.accountSummary("healthy", "cd".repeat(32))

    /** Tests fallback from the restored profile to a healthy signing profile. */
    @Test
    fun recoveryOfTheRestoredProfileLeavesTheHealthyProfileUsable() =
        runBlocking {
            fixture(blocked, healthy).use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(healthy.label, fixture.appState.activeAccountRef)
                assertTrue(fixture.appState.onboardingRecoveryRequired(blocked.label))
            }
        }

    /** Keeps the single blocked profile available through the existing consent action. */
    @Test
    fun soleRecoveryProfileReachesTheSavedProfileConsentAction() =
        runBlocking {
            fixture(blocked).use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Onboarding, fixture.appState.phase)
                assertNull(fixture.appState.activeAccountRef)
                assertTrue(onboardingSavedAccounts(fixture.appState).single().recoveryRequired)
            }
        }

    /** A cold tap for a blocked profile leaves the healthy restored account active. */
    @Test
    fun coldNotificationForARecoveryProfileKeepsTheRestoredHealthyProfile() =
        runBlocking {
            fixture(healthy, blocked).use { fixture ->
                val target = NotificationScenario.target(accountRef = blocked.label, groupIdHex = "12".repeat(32))
                fixture.appState.notificationOpenPriority
                    .beginRoute(requestId = 1, target = target, stageColdStart = true)
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(healthy.label, fixture.appState.activeAccountRef)
                assertTrue(fixture.appState.onboardingRecoveryRequired(blocked.label))
            }
        }

    /** A cold tap cannot implicitly open an unfinished profile's setup controller. */
    @Test
    fun coldNotificationForAnUnfinishedProfileDoesNotOpenItsSetup() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(healthy, blocked),
                emitStartupNotification = false,
                onOnboardingSnapshot = { if (it == blocked.label) setupSnapshot() else null },
            ).use { fixture ->
                val target = NotificationScenario.target(accountRef = blocked.label, groupIdHex = "12".repeat(32))
                fixture.appState.notificationOpenPriority
                    .beginRoute(requestId = 1, target = target, stageColdStart = true)
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(healthy.label, fixture.appState.activeAccountRef)
                assertNull(fixture.appState.accountSetup.controller)
            }
        }

    /** A checkpoint that appears after the initial account read cannot open from a cold notification. */
    @Test
    fun coldNotificationSkipsSetupDiscoveredAtActivation() =
        runBlocking {
            val targetSetupReads = AtomicInteger()
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(healthy, blocked),
                emitStartupNotification = false,
                onOnboardingSnapshot = {
                    if (it == blocked.label && targetSetupReads.incrementAndGet() > 1) setupSnapshot() else null
                },
            ).use { fixture ->
                val target = NotificationScenario.target(accountRef = blocked.label, groupIdHex = "12".repeat(32))
                fixture.appState.notificationOpenPriority
                    .beginRoute(requestId = 1, target = target, stageColdStart = true)
                fixture.bootstrap()
                assertTrue(targetSetupReads.get() > 1)
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(healthy.label, fixture.appState.activeAccountRef)
                assertNull(fixture.appState.accountSetup.controller)
                assertFalse(fixture.appState.accountSetup.eligible(blocked))
            }
        }

    /** An unavailable checkpoint read affects only the account it belongs to. */
    @Test
    fun temporaryRecoveryReadFailureDoesNotStrandAnotherProfile() =
        runBlocking {
            fixture(blocked, healthy, recoveryRead = { account ->
                if (account == blocked.label) error("test account checkpoint unavailable")
                false
            }).use { fixture ->
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(healthy.label, fixture.appState.activeAccountRef)
                val eligibility = fixture.appState.accountSetup.eligibilityState
                assertTrue(eligibility.isReadFailed(blocked.label))
            }
        }

    /** Gives the first profile the restored selection and allows controlled recovery-state reads. */
    private fun fixture(
        vararg accounts: AccountSummaryFfi,
        recoveryRead: (String) -> Boolean = { it == blocked.label },
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = accounts.toList(),
        emitStartupNotification = false,
        onOnboardingRecoveryRequired = recoveryRead,
    )
}
