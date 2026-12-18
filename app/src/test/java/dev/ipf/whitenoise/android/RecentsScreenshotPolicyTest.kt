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
class RecentsScreenshotSdkPolicyTest {
    /** The Recents switch is driven only on API 33 and later, with the flag following App Lock. */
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

/** With the default `sdkInt`, the policy and the Activity adapter follow the platform the app runs on. */
@RunWith(RobolectricTestRunner::class)
class RecentsScreenshotPolicyTest {
    /** The default-SDK helper and the activity adapter both forward the policy to the platform switch. */
    @Test
    fun defaultSdkAndActivityAdapterPassThePolicyToThePlatformSwitch() = assertPolicyOnRunningSdk(listOf(false, true))

    /** Below API 33 neither the default-SDK helper nor the activity adapter touches the platform switch. */
    @Test
    @Config(sdk = [30])
    fun defaultSdkAndActivityAdapterSkipThePlatformSwitchBelowApi33() = assertPolicyOnRunningSdk(emptyList())

    private fun assertPolicyOnRunningSdk(expected: List<Boolean>) {
        val calls = mutableListOf<Boolean>()
        val activity = Robolectric.buildActivity(RecentsRecordingActivity::class.java).setup().get()

        listOf(true, false).forEach { required ->
            applyRecentsScreenshotPolicy(appLockRequired = required) { calls += it }
            activity.applyRecentsScreenshotPolicy(appLockRequired = required)
        }

        assertEquals("default sdkInt on API ${Build.VERSION.SDK_INT}", expected, calls)
        assertEquals("activity adapter on API ${Build.VERSION.SDK_INT}", expected, activity.recentsScreenshotCalls)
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
