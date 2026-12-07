package dev.ipf.whitenoise.android

import android.os.Build
import androidx.activity.ComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** The Recents snapshot switch follows App Lock on API 33+ and is left alone where the platform has none. */
class RecentsScreenshotSdkPolicyTest {
    @Test
    fun policyFollowsAppLockOnlyWhereThePlatformHasTheSwitch() {
        listOf(
            Build.VERSION_CODES.R to emptyList(),
            Build.VERSION_CODES.S_V2 to emptyList(),
            Build.VERSION_CODES.TIRAMISU to listOf(false, true),
            Build.VERSION_CODES.UPSIDE_DOWN_CAKE to listOf(false, true),
        ).forEach { (sdk, expected) ->
            val calls = mutableListOf<Boolean>()

            applyRecentsScreenshotPolicy(appLockRequired = true, sdkInt = sdk) { calls += it }
            applyRecentsScreenshotPolicy(appLockRequired = false, sdkInt = sdk) { calls += it }

            assertEquals("sdk $sdk", expected, calls)
        }
    }
}

/** The Activity adapter hands the policy to the platform's own Recents snapshot switch. */
@RunWith(RobolectricTestRunner::class)
class RecentsScreenshotPolicyTest {
    @Test
    fun activityAdapterPassesThePolicyToThePlatformSwitch() {
        val activity = Robolectric.buildActivity(RecentsRecordingActivity::class.java).setup().get()

        activity.applyRecentsScreenshotPolicy(appLockRequired = true)
        activity.applyRecentsScreenshotPolicy(appLockRequired = false)

        assertEquals(listOf(false, true), activity.recentsScreenshotCalls)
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
