package dev.ipf.whitenoise.android.state

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeBootstrapAction
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeBootstrapSnapshot
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeSupervisionOutcome
import dev.ipf.whitenoise.android.notifications.decideNotificationRuntimeBootstrap
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.NotificationDeliverySelector
import kotlinx.coroutines.runBlocking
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
}
