package dev.ipf.whitenoise.android.state

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.CapabilityFallbackServiceRequests
import dev.ipf.whitenoise.android.notifications.ForegroundStartTrigger
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationBootstrapCoordinator
import dev.ipf.whitenoise.android.notifications.NotificationBootstrapDiagnostic
import dev.ipf.whitenoise.android.notifications.NotificationBootstrapHost
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeBootstrapAction
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeBootstrapSnapshot
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeRetryPolicy
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeSupervisionOutcome
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeSupervisor
import dev.ipf.whitenoise.android.notifications.decideNotificationRuntimeBootstrap
import dev.ipf.whitenoise.android.notifications.superviseConnectionRound
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.NotificationDeliverySelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Invariant gate: a connection the user chose is retried and reported, never switched off by a failure (#6352). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class KeptConnectionRetryCoverageTest : NotificationDeliveryModeTestBase() {
    @get:Rule
    val composeRule = createComposeRule()

    /** Using up the quick attempts retries later, whoever started the service, while the choice is on. */
    @Test
    fun usedUpAttemptsKeepAWantedConnectionTrying() {
        listOf(true, false).forEach { userOwned ->
            val decision = exhaustedDecision(userOwned = userOwned, wanted = true)
            assertEquals(NotificationRuntimeBootstrapAction.RetryLater, decision)
        }
        assertEquals(
            NotificationRuntimeBootstrapAction.StopAfterExhaustion,
            exhaustedDecision(userOwned = true, wanted = false),
        )
    }

    /** Removing one account while the connection waits for its next round leaves the retries of the other running. */
    @Test
    fun removingAnAccountDuringTheWaitKeepsTheOtherConnected() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            fixture(
                platform = RecordingNativePushFallbackPlatform(context),
                nativeEnabled = false,
                accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
            ).use { fixture ->
                fixture.bootstrap()
                val host = AccountRemovedDuringWaitHost(fixture.appState)
                val action =
                    fixture.runWithMainLooperPumping {
                        NotificationBootstrapCoordinator(host).run(
                            initialTrigger = ForegroundStartTrigger.UserToggle,
                            bootstrapStartId = 1,
                            stopWhenFinished = false,
                        )
                    }

                assertEquals(ACCOUNT_B, fixture.appState.activeAccountRef)
                assertEquals(listOf(true, false), host.stalledReports)
                assertEquals("the second round starts the runtime", 2, host.rounds)
                assertEquals(NotificationRuntimeBootstrapAction.Finish, action)
            }
        }

    /** Android refusing the service keeps the saved choice and shows that nothing is running for it. */
    @Test
    fun aRefusedServiceStartKeepsTheChoiceAndReportsIt() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            fixture(platform = RecordingNativePushFallbackPlatform(context), nativeEnabled = false).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                assertFalse(delivery.backgroundConnectionStalled)

                fixture.runOnMainLooperPumping { fixture.appState.onBackgroundConnectionStartRejected() }

                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertTrue("the next reboot must start it again", BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(delivery.backgroundConnectionStalled)

                delivery.connectionStalled = false
                assertFalse("a started connection clears the warning", delivery.backgroundConnectionStalled)
            }
        }

    /** The chosen local row says that it is not connected instead of promising a connection. */
    @Test
    fun settingsShowThatTheChosenConnectionIsNotRunning() {
        composeRule.setUiOtherContent {
            NotificationDeliverySelector(
                selectedMode = NotificationDeliveryMode.Local,
                capability = NativePushCapability.Available,
                enabled = true,
                onSelect = {},
                localStalled = true,
            )
        }

        composeRule.onNodeWithTag("notification-delivery.local").assertIsSelected()
        composeRule.onNodeWithText(context.getString(R.string.notification_delivery_local_stalled)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.notification_delivery_local_detail)).assertDoesNotExist()
    }

    /** The production decision after a round that used up its four attempts with nothing newer queued. */
    private fun exhaustedDecision(
        userOwned: Boolean,
        wanted: Boolean,
    ): NotificationRuntimeBootstrapAction =
        decideNotificationRuntimeBootstrap(
            outcome = NotificationRuntimeSupervisionOutcome.Exhausted(attempts = 4, failureClass = "IllegalState"),
            snapshot =
                NotificationRuntimeBootstrapSnapshot(
                    attemptedStartId = 1,
                    latestStartId = 1,
                    attemptedPushWakeGeneration = null,
                    pendingPushWakeGeneration = 0L,
                    completedPushWakeGeneration = 0L,
                    pendingNativePushRegistrationSync = false,
                    pendingUserOwnedStart = userOwned,
                    backgroundConnectionEnabled = wanted,
                ),
        ).action

    /** Runs production rounds: the first cannot start, and the active account is removed before the second. */
    private class AccountRemovedDuringWaitHost(
        private val appState: WhiteNoiseAppState,
    ) : NotificationBootstrapHost {
        private val supervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 1))
        val stalledReports = mutableListOf<Boolean>()
        var rounds = 0

        override val latestStartId = 1
        override val pendingPushWakeGeneration = 0L
        override var completedPushWakeGeneration = 0L
        override var pendingUserOwnedStart = false
        override val pendingNativePushRegistrationSync = false
        override val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        /** Notifications count as allowed here, so the saved choice alone answers. */
        override suspend fun keepConnectedMayRun() = appState.backgroundConnectionEnabled

        /** Starts the real runtime from the second round on. */
        override suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome {
            rounds += 1
            return supervisor.superviseConnectionRound(
                appState = appState,
                trigger = trigger,
                startRuntime = {
                    check(rounds > 1) { "receiver down" }
                    appState.ensureNotificationRuntimeStarted()
                    true
                },
            )
        }

        /** Removes the active account instead of waiting. */
        override suspend fun awaitNextStart() {
            withContext(Dispatchers.Main) { checkNotNull(appState.signOutAndWipeActiveAccount()) }
        }

        /** Records each report in order. */
        override fun onConnectionStalled(stalled: Boolean) {
            stalledReports += stalled
        }

        override fun onCapabilityFallbackStarted(generations: Set<Long>) = Unit

        override fun onCapabilityFallbackUnavailable(generations: Set<Long>) = Unit

        override fun recordPendingPushWakeCatchUp() = Unit

        override fun releaseConnection(startId: Int) = error("the wanted connection must stay")

        override fun onDiagnostic(
            event: NotificationBootstrapDiagnostic,
            attempts: Int,
        ) = Unit
    }
}
