package dev.ipf.whitenoise.android.state

import android.Manifest
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A Firebase token read that never completes cannot leave a Push selection holding the delivery choices. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FcmTokenReadTimeoutTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    /** Starts on the persistent connection with the notification permission granted. */
    @Before
    fun resetDeliveryState() {
        BackgroundConnectionPreferences.setEnabledDurably(context, true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Stops the foreground service a test may have started. */
    @After
    fun stopTestService() {
        NotificationStreamForegroundService.stop(context)
    }

    /** A stalled token read fails the selection within its bound, frees both locks and keeps Local delivery. */
    @Test
    fun stalledTokenReadEndsThePushSelection() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(AccountSummaryFfi(ACCOUNT, "$ACCOUNT-id", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi(ACCOUNT, "$ACCOUNT-id", true, false),
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(context),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = { awaitCancellation() },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            try {
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                delivery.fcmTokenReadTimeoutMs = 300L

                val selected =
                    fixture.runWithMainLooperPumping {
                        withTimeoutOrNull(5_000L) {
                            fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                        }
                    }

                assertNotNull("the selection must end within the read's bound", selected)
                assertFalse("a selection without a token does not succeed", selected!!)
                assertFalse("the busy flag clears", delivery.notificationDeliveryModeBusy)
                assertFalse("the mode lock is released", delivery.notificationDeliveryModeMutex.isLocked)
                assertFalse("the sync lock is released", delivery.nativePushSyncMutex.isLocked)
                assertFalse("nothing registers", fixture.notificationSettings(ACCOUNT).nativePushEnabled)
            } finally {
                fixture.close()
            }
        }

    private companion object {
        const val ACCOUNT = "account-a"
    }
}
