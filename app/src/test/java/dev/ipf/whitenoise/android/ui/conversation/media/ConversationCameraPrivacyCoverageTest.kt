package dev.ipf.whitenoise.android.ui.conversation.media

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The in-app camera runs above a stopped MainActivity, so it must apply the app's window policy itself: the
 * chat-screenshot preference sets FLAG_SECURE, App Lock keeps the window secure while it is in the background, and
 * a return from the background asks App Lock and closes the camera when the lock shows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationCameraPrivacyCoverageTest {
    private val policy = FakePolicy()
    private val controllers = mutableListOf<ActivityController<GuardedCameraActivity>>()

    @After
    fun tearDown() {
        controllers.filterNot { it.get().isDestroyed }.forEach { it.pause().stop().destroy() }
        GuardedCameraActivity.policy = null
    }

    @Test
    fun theScreenshotPreferenceDecidesFlagSecureLikeMainActivity() {
        policy.allowScreenshots = false
        assertTrue("disallowed chat screenshots secure the camera", launch().get().isSecure())

        policy.allowScreenshots = true
        val allowed = launch()
        assertFalse("allowed chat screenshots leave the camera capturable", allowed.get().isSecure())
        allowed.pause()
        assertFalse("without App Lock the camera stays capturable", allowed.get().isSecure())
    }

    @Test
    fun appLockKeepsTheViewfinderOutOfRecentsUntilTheNextResume() {
        policy.lockRequired = true
        val camera = launch()
        assertFalse("the unlocked camera is capturable while shown", camera.get().isSecure())

        camera.pause()
        assertTrue("pausing secures the window before Recents captures it", camera.get().isSecure())
        camera.stop()
        assertTrue(camera.get().isSecure())

        camera.restart().resume()
        assertFalse("an allowed return releases the background flag", camera.get().isSecure())
        assertFalse(camera.get().isFinishing)
    }

    @Test
    fun returningFromTheBackgroundAsksAppLockAndClosesWhenItShows() {
        policy.lockRequired = true
        policy.showsOnReturn = true
        val camera = launch()
        assertEquals("opening the camera from an unlocked chat asks nothing", 0, policy.returns)

        camera.pause().stop()
        camera.restart()

        assertEquals("a return from the background asks App Lock once", 1, policy.returns)
        assertTrue("the camera closes so MainActivity shows the lock", camera.get().isFinishing)
        assertTrue("the closing camera keeps its window secure", camera.get().isSecure())
    }

    @Test
    fun aReturnWithinTheLockDelayKeepsTheCamera() {
        policy.lockRequired = true
        val camera = launch()

        camera.pause().stop()
        camera.restart().resume()

        assertEquals(1, policy.returns)
        assertFalse(camera.get().isFinishing)
    }

    @Test
    fun aConfigurationChangeIsNotAReturnFromTheBackground() {
        policy.lockRequired = true
        policy.showsOnReturn = true
        val camera = launch()

        camera.recreate()

        assertEquals("rotating the camera must not ask App Lock", 0, policy.returns)
        assertFalse(camera.get().isFinishing)
    }

    @Test
    fun aProcessRestoreAsksAppLockBeforeShowingTheCamera() {
        policy.lockRequired = true
        policy.showsOnReturn = true
        GuardedCameraActivity.policy = policy
        val restored = Robolectric.buildActivity(GuardedCameraActivity::class.java).also(controllers::add)

        restored.create(Bundle())

        assertEquals("the restore asks App Lock before the camera shows", 1, policy.returns)
        assertTrue("a restored camera closes when the lock shows", restored.get().isFinishing)
        assertFalse("the closing camera composes nothing", restored.get().contentShown)
        restored.start()
        assertEquals("starting the closing camera asks nothing more", 1, policy.returns)
    }

    @Test
    fun aLockAlreadyShowingClosesTheCamera() {
        policy.lockVisible = true
        val camera = launch().get()
        assertTrue(camera.isFinishing)
        assertFalse("the camera never composes over a showing lock", camera.contentShown)
        assertTrue(camera.isSecure())
    }

    @Test
    fun aLockShowingWhenTheCameraResumesClosesIt() {
        val camera = launch()
        assertTrue("an unlocked launch shows the camera", camera.get().contentShown)

        camera.pause()
        policy.lockVisible = true
        camera.resume()

        assertTrue("a resume under the lock closes the camera", camera.get().isFinishing)
        assertTrue(camera.get().isSecure())
    }

    @Test
    fun theProductionCameraInstallsTheGuardBeforeItShowsContent() {
        val onCreate = appModuleSource("$MEDIA/ConversationCameraActivity.kt").functionBody("onCreate")
        val install =
            onCreate.indexOf("ConversationCameraPrivacyGuard.install(this, restored = savedInstanceState != null)")
        assertTrue("ConversationCameraActivity must install the privacy guard", install >= 0)
        assertTrue(
            "a camera closing for App Lock must not set content",
            "ConversationCameraPrivacyGuard.install(this, restored = savedInstanceState != null)) return" in onCreate,
        )
        assertTrue("the guard must be installed before the camera content", install < onCreate.indexOf("setContent"))
        assertTrue("the guard must be installed before an early finish", install < onCreate.indexOf("finish()"))

        // The production policy reads the same state MainActivity applies to its own window.
        val policy = appModuleSource("$MEDIA/ConversationCameraPrivacy.kt")
        assertTrue("AppStateCameraPrivacyPolicy((activity.application as WhiteNoiseApplication).appState)" in policy)
        assertTrue(policy.contains("allowScreenshots: Boolean get() = appState.allowChatScreenshotsInChats"))
        assertTrue("lockRequired: Boolean get() = appState.appLock.shouldSecureWindowWhileBackgrounded()" in policy)
        assertTrue(policy.contains("lockVisible: Boolean get() = appState.appLock.screenVisible"))
        assertTrue(policy.contains("evaluateReturn() = appState.appLock.maybeShowForForeground()"))
    }

    private fun launch(): ActivityController<GuardedCameraActivity> {
        GuardedCameraActivity.policy = policy
        return Robolectric.buildActivity(GuardedCameraActivity::class.java).also(controllers::add).setup()
    }

    private fun ComponentActivity.isSecure() = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private class FakePolicy : ConversationCameraPrivacyPolicy {
        override var allowScreenshots = true
        override var lockRequired = false
        override var lockVisible = false
        var showsOnReturn = false
        var returns = 0

        override fun evaluateReturn() {
            returns += 1
            if (showsOnReturn) lockVisible = true
        }
    }
}

private const val MEDIA = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media"

/** Stands in for the camera Activity, which needs CameraX, with the same guard install. */
internal class GuardedCameraActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val showing =
            ConversationCameraPrivacyGuard.install(
                this,
                restored = savedInstanceState != null,
                policy = checkNotNull(policy),
            )
        if (showing) contentShown = true
    }

    /** Whether onCreate went on to set content, as the camera does when the guard lets it. */
    var contentShown = false
        private set

    companion object {
        var policy: ConversationCameraPrivacyPolicy? = null
    }
}
