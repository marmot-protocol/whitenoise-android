package dev.ipf.whitenoise.android

import android.os.Build
import androidx.activity.ComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Recents snapshot switch follows App Lock on API 33+ and is left alone where the platform has none. */
@RunWith(RobolectricTestRunner::class)
class RecentsScreenshotPolicyTest {
    @Test
    @Config(sdk = [33, 34])
    fun appLockDisablesTheRecentsSnapshotAndDisablingItRestoresIt() {
        val calls = mutableListOf<Boolean>()

        applyRecentsScreenshotPolicy(appLockRequired = true) { calls += it }
        applyRecentsScreenshotPolicy(appLockRequired = false) { calls += it }

        assertEquals(listOf(false, true), calls)
    }

    @Test
    @Config(sdk = [30])
    fun apiBelow33HasNoRecentsSwitchSoNothingIsCalled() {
        val calls = mutableListOf<Boolean>()

        applyRecentsScreenshotPolicy(appLockRequired = true) { calls += it }

        assertEquals(emptyList<Boolean>(), calls)
    }

    @Test
    fun policyReadsTheSdkItIsGiven() {
        val calls = mutableListOf<Boolean>()

        applyRecentsScreenshotPolicy(true, Build.VERSION_CODES.S_V2) { calls += it }
        applyRecentsScreenshotPolicy(true, Build.VERSION_CODES.TIRAMISU) { calls += it }

        assertEquals(listOf(false), calls)
    }

    @Test
    @Config(sdk = [33, 34])
    fun activityAdapterPassesThePolicyToThePlatformSwitch() {
        val activity = Robolectric.buildActivity(RecentsRecordingActivity::class.java).setup().get()

        activity.applyRecentsScreenshotPolicy(appLockRequired = true)
        activity.applyRecentsScreenshotPolicy(appLockRequired = false)

        assertEquals(listOf(false, true), activity.recentsScreenshotCalls)
    }

    @Test
    @Config(sdk = [30])
    fun activityAdapterSkipsThePlatformSwitchBelowApi33() {
        val activity = Robolectric.buildActivity(RecentsRecordingActivity::class.java).setup().get()

        activity.applyRecentsScreenshotPolicy(appLockRequired = true)

        assertEquals(emptyList<Boolean>(), activity.recentsScreenshotCalls)
    }
}

/** Records every value the production adapter hands to the platform's Recents snapshot switch. */
class RecentsRecordingActivity : ComponentActivity() {
    val recentsScreenshotCalls = mutableListOf<Boolean>()

    override fun setRecentsScreenshotEnabled(enabled: Boolean) {
        recentsScreenshotCalls += enabled
        super.setRecentsScreenshotEnabled(enabled)
    }
}
