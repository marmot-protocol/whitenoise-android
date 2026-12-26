package dev.ipf.whitenoise.android.state

import android.app.NotificationManager
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Reconciliation reads Android's notification state off the main thread, where an account switch can overtake it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class DeliveryReconciliationAccountSwitchTest : NotificationDeliveryModeTestBase() {
    /** An account switch during that read drops the pass, so one account's settings never reach another (#6381). */
    @Test
    @Config(shadows = [NotificationSwitchReadGate::class])
    fun anAccountSwitchDuringTheNotificationReadAppliesNoStaleSettings() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                NotificationSwitchReadGate.arm()
                val delivery = fixture.appState.notificationDelivery
                val reconciled =
                    fixture.runOnMainLooperPumping {
                        val pass = delivery.notificationScope.async { delivery.reconcileNotificationDeliveryMode() }
                        withTimeout(2_000L) {
                            while (NotificationSwitchReadGate.reading.count != 0L) delay(1L)
                        }
                        fixture.appState.accountSwitchHandoff.beginRequest()
                        NotificationSwitchReadGate.release.countDown()
                        withTimeout(2_000L) {
                            while (pass.isActive && platform.starts.isEmpty()) delay(1L)
                        }
                        val finished = pass.isCompleted
                        if (!finished) pass.cancel()
                        if (finished) pass.await() else null
                    }
                assertTrue("an overtaken reconciliation starts nothing", platform.starts.isEmpty())
                assertEquals(false, reconciled)
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                NotificationSwitchReadGate.release.countDown()
                fixture.close()
            }
        }
}

/** Holds the notification-switch read that delivery reconciliation makes until the test releases it. */
@Implements(NotificationManager::class)
class NotificationSwitchReadGate : ShadowNotificationManager() {
    /** Blocks only the read inside `notificationsShown`, so every other caller gets its answer at once. */
    @Implementation
    override fun areNotificationsEnabled(): Boolean {
        if (Throwable().stackTrace.any { "notificationsShown" in it.className }) {
            reading.countDown()
            release.await(5L, TimeUnit.SECONDS)
        }
        return super.areNotificationsEnabled()
    }

    companion object {
        @Volatile
        var reading = CountDownLatch(1)

        @Volatile
        var release = CountDownLatch(1)

        /** Starts a test with a closed gate that no read has reached yet. */
        fun arm() {
            reading = CountDownLatch(1)
            release = CountDownLatch(1)
        }
    }
}
