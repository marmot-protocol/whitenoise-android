package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.biometrics.BiometricManager
import android.net.Uri
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.ChatScreenshotPreferences
import dev.ipf.whitenoise.android.ui.navigation.ColdCameraRestoreTestApplication
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import java.util.concurrent.TimeUnit

/** Verifies ConversationCameraActivity matches MainActivity window security and enforces App Lock boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MediaDecodeTestApplication::class)
class ConversationCameraActivitySecurityTest {
    private lateinit var application: WhiteNoiseApplication

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        application
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceLocked(false)
    }

    @After
    fun tearDown() {
        shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceLocked(false)
        application.initializedAppState()?.setAppLockScreenVisibleForTest(false)
    }

    /** With App Lock off and chat screenshots allowed, the camera leaves FLAG_SECURE clear like MainActivity. */
    @Test
    fun leavesFlagSecureClearWhenAppLockOffAndScreenshotsAllowed() {
        val controller = Robolectric.buildActivity(ConversationCameraActivity::class.java, launchIntent()).create()
        val activity = controller.get()
        try {
            assertFalse(activity.isFinishing)
            assertTrue(activity.cameraAdmitted)
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0)
        } finally {
            controller.destroy()
        }
    }

    /** Disallowing chat screenshots retains FLAG_SECURE on create and releases its reference on destroy. */
    @Test
    fun retainsFlagSecureWhenChatScreenshotsDisallowedAndReleasesOnDestroy() {
        val prefs = application.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        ChatScreenshotPreferences.editAllowChatScreenshots(prefs.edit(), enabled = false).commit()
        val controller = Robolectric.buildActivity(ConversationCameraActivity::class.java, launchIntent()).create()
        val activity = controller.get()
        try {
            assertFalse(activity.isFinishing)
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        } finally {
            controller.destroy()
        }
        assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0)
    }

    /** Requiring App Lock retains FLAG_SECURE even when chat screenshots are allowed, releasing on destroy. */
    @Test
    fun retainsFlagSecureWhenAppLockRequiredAndReleasesOnDestroy() {
        enableUnlockedAppLock(AppLockDelay.OneMinute)
        val controller =
            Robolectric
                .buildActivity(ConversationCameraActivity::class.java, launchIntent())
                .create()
                .start()
                .resume()
        val activity = controller.get()
        try {
            assertFalse(activity.isFinishing)
            assertTrue(activity.cameraAdmitted)
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        } finally {
            controller.destroy()
        }
        assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0)
    }

    /**
     * An unhandled configuration change inside the App Lock grace period hides the preview until post-start
     * restores foreground admission, then resumes without finishing the camera.
     */
    @Test
    fun survivesConfigurationRecreationInsideAppLockGracePeriod() {
        enableUnlockedAppLock(AppLockDelay.OneMinute)
        val first =
            Robolectric
                .buildActivity(ConversationCameraActivity::class.java, launchIntent())
                .create()
                .start()
                .resume()
        assertFalse(first.get().isFinishing)
        assertTrue(first.get().cameraAdmitted)

        val updatedConfig = Configuration(first.get().resources.configuration).apply { fontScale = 1.25f }
        first.configurationChange(updatedConfig)
        val recreated = first.get()
        try {
            awaitAppLockEvaluation()
            assertFalse("config recreation inside grace period must not finish camera", recreated.isFinishing)
            assertTrue("recreated camera must admit preview after post-start and resume", recreated.cameraAdmitted)
        } finally {
            first.destroy()
        }
    }

    /**
     * Creating the camera before post-start foreground admission runs keeps the preview hidden until
     * onActivityPostStarted and onResume confirm App Lock grace.
     */
    @Test
    fun hidesPreviewDuringCreateUntilPostStartRestoresAppLockForegroundAdmission() {
        enableUnlockedAppLock(AppLockDelay.OneMinute)
        // Background transition records the grace baseline and clears foregroundWorkAllowed.
        application.appState.setAppInForeground(foreground = false, dismissRetainedVisibleConversation = false)
        assertFalse(application.appState.appLock.foregroundWorkAllowed)

        val recreated = Robolectric.buildActivity(ConversationCameraActivity::class.java, launchIntent()).create()
        val activity = recreated.get()
        try {
            assertFalse("onCreate must wait for post-start before finishing", activity.isFinishing)
            assertFalse("preview must stay hidden before foreground admission", activity.cameraAdmitted)

            recreated.start().resume()
            awaitAppLockEvaluation()
            assertFalse(activity.isFinishing)
            assertTrue(activity.cameraAdmitted)
        } finally {
            recreated.destroy()
        }
    }

    /** When App Lock has no grace window (Immediately), recreation hides the preview and finishes on resume. */
    @Test
    fun finishesOnResumeWhenAppLockExpiresAcrossRecreation() {
        enableUnlockedAppLock(AppLockDelay.Immediately)
        application.appState.setAppInForeground(foreground = false, dismissRetainedVisibleConversation = false)
        assertFalse(application.appState.appLock.foregroundWorkAllowed)

        val recreated = Robolectric.buildActivity(ConversationCameraActivity::class.java, launchIntent()).create()
        val activity = recreated.get()
        try {
            assertFalse("preview must stay hidden before resume", activity.cameraAdmitted)
            recreated.start().resume()
            awaitAppLockEvaluation()
            assertTrue("expired App Lock must finish the camera on resume", activity.isFinishing)
            assertFalse(activity.cameraAdmitted)
        } finally {
            recreated.destroy()
        }
    }

    /** Leaving foreground without a config change finishes the camera so return goes through MainActivity. */
    @Test
    fun finishesOnNonConfigurationStop() {
        val controller =
            Robolectric
                .buildActivity(ConversationCameraActivity::class.java, launchIntent())
                .create()
                .start()
                .resume()
        val activity = controller.get()
        try {
            assertFalse(activity.isFinishing)
            controller.pause().stop()
            assertTrue(activity.isFinishing)
        } finally {
            controller.destroy()
        }
    }

    /** Launching the camera while App Lock covers the app finishes immediately. */
    @Test
    fun finishesOnCreateWhenAppLockScreenIsVisible() {
        application.appState.setAppLockScreenVisibleForTest(true)
        val controller = Robolectric.buildActivity(ConversationCameraActivity::class.java, launchIntent()).create()
        try {
            assertTrue(controller.get().isFinishing)
        } finally {
            controller.destroy()
        }
    }

    /** Resuming the camera after App Lock activates finishes immediately. */
    @Test
    fun finishesOnResumeWhenAppLockActivates() {
        application.appState.setAppLockScreenVisibleForTest(false)
        val controller =
            Robolectric
                .buildActivity(ConversationCameraActivity::class.java, launchIntent())
                .create()
                .start()
                .resume()
        try {
            assertFalse(controller.get().isFinishing)
            controller.pause()
            application.appState.setAppLockScreenVisibleForTest(true)
            controller.resume()
            assertTrue(controller.get().isFinishing)
            assertFalse(controller.get().cameraAdmitted)
        } finally {
            controller.destroy()
        }
    }

    /** Launching the camera while the device keyguard is locked finishes immediately. */
    @Test
    fun finishesOnCreateWhenDeviceIsLocked() {
        shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceLocked(true)
        val controller = Robolectric.buildActivity(ConversationCameraActivity::class.java, launchIntent()).create()
        try {
            assertTrue(controller.get().isFinishing)
        } finally {
            controller.destroy()
        }
    }

    /** A cold process restore straight into the camera fails closed and secures the window when App Lock is enabled. */
    @Test
    @Config(sdk = [36], application = ColdCameraRestoreTestApplication::class)
    fun finishesOnColdRestoreWhenAppLockPreferenceEnabled() {
        val coldApp = ApplicationProvider.getApplicationContext<ColdCameraRestoreTestApplication>()
        coldApp
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, true)
            .commit()
        val controller =
            Robolectric.buildActivity(ConversationCameraActivity::class.java, launchIntent(coldApp)).create()
        try {
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertNull(coldApp.initializedAppState())
        } finally {
            controller.destroy()
        }
    }

    private fun enableUnlockedAppLock(delay: AppLockDelay) {
        Shadow
            .extract<ShadowBiometricManager>(application.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(true)
        application
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, true)
            .putString(AppLockController.APP_LOCK_DELAY_KEY, delay.preferenceValue)
            .commit()
        val lock = application.appState.appLock
        lock.refreshCredentialAvailability()
        // Seed lastUnlockBaseline before foregrounding so maybeShowForForeground evaluates synchronously.
        lock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
        application.appState.setAppInForeground(foreground = true, dismissRetainedVisibleConversation = false)
        if (lock.screenVisible) {
            lock.sessions.clear()
            lock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
        }
        assertTrue(lock.required)
        assertTrue(lock.credentialAvailable)
        assertFalse(lock.evaluationPending)
        assertFalse(lock.screenVisible)
        assertTrue(lock.foregroundWorkAllowed)
    }

    private fun awaitAppLockEvaluation() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (application.appState.appLock.evaluationPending && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun launchIntent(context: Context = application): Intent =
        CaptureConversationMedia().createIntent(
            context,
            CameraOutputs(Uri.parse("file:///test-photo.jpg"), Uri.parse("file:///test-video.mp4")),
        )
}
