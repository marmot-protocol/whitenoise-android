package dev.ipf.whitenoise.android

import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.ui.common.releaseSecureFlag
import dev.ipf.whitenoise.android.ui.common.retainSecureFlag
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Activity's App Lock reference to `FLAG_SECURE`, driven through a real window and a real lifecycle. The lock
 * cover is a plain state value here, since what clears it is the controller's business and is tested there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppLockBackgroundSecureFlagTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var coverVisible by mutableStateOf(true)
    private val window: Window get() = composeRule.activity.window
    private val flag = AppLockBackgroundSecureFlag { window }

    /**
     * A credential check that finishes after a pause and resume clears the cover with no lifecycle callback to
     * follow, so the reference must go the moment the cover does.
     */
    @Test
    fun coverClearedWhileResumedGivesTheReferenceBack() {
        mountRelease()
        pauseAndResumeUnderTheCover()
        assertTrue("the cover still hides the app, so the window stays secure", windowIsSecure())

        coverVisible = false
        composeRule.waitForIdle()

        assertFalse("no cover and no other holder, so capture is allowed again", windowIsSecure())
    }

    /** A cover that clears while the Activity is paused keeps the window secure for the Recents snapshot. */
    @Test
    fun coverClearedWhilePausedKeepsTheReferenceUntilResume() {
        mountRelease()
        composeRule.runOnUiThread { flag.retainIf(required = true) }
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)

        coverVisible = false
        composeRule.waitForIdle()
        assertTrue("Recents may still capture a paused Activity", windowIsSecure())

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        assertFalse(windowIsSecure())
    }

    /**
     * Returning to a locked app raises the cover before the content recomposes, so the resume must read the cover as
     * it stands now. A value captured by the last composition would release the reference under the cover.
     */
    @Test
    fun resumeBeforeRecompositionKeepsTheReferenceUnderANewCover() {
        coverVisible = false
        mountRelease()
        composeRule.runOnUiThread { flag.retainIf(required = true) }
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        composeRule.mainClock.autoAdvance = false

        coverVisible = true
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)

        assertTrue("the cover is up again, so the Activity must still hold its reference", windowIsSecure())
    }

    /** A protected screen or the screenshot preference keeps the window secure after this reference is gone. */
    @Test
    fun anotherHolderKeepsTheWindowSecureAfterTheCoverClears() {
        mountRelease()
        composeRule.runOnUiThread { window.retainSecureFlag() }
        pauseAndResumeUnderTheCover()

        coverVisible = false
        composeRule.waitForIdle()
        assertTrue("the other holder's reference must survive", windowIsSecure())

        composeRule.runOnUiThread { window.releaseSecureFlag() }
        assertFalse("only one reference was ever taken for App Lock", windowIsSecure())
    }

    /** With App Lock off the Activity takes no reference, so there is nothing to give back. */
    @Test
    fun appLockOffTakesNoReference() {
        composeRule.runOnUiThread { flag.retainIf(required = false) }

        assertFalse(windowIsSecure())
    }

    /** Hosts the release effect the way the Activity's content does. */
    private fun mountRelease() {
        composeRule.setContent { AppLockBackgroundSecureFlagRelease(flag) { coverVisible } }
        composeRule.waitForIdle()
    }

    /** Replays the Activity's own calls around a pause and resume with the lock cover up throughout. */
    private fun pauseAndResumeUnderTheCover() {
        composeRule.runOnUiThread { flag.retainIf(required = true) }
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.runOnUiThread { flag.releaseUnless(coverVisible) }
        composeRule.waitForIdle()
    }

    /** Reads the flag from the window itself, which is what the system consults for capture. */
    private fun windowIsSecure(): Boolean = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
}
