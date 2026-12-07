package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Firebase must not request an FCM token before an account selects native push (#4081). The manifest
 * keeps Firebase Messaging auto-init off and only the delivery controller turns it on: a sync for accounts
 * already on Push does so right before its token read, and a new Push selection reads its token with it off
 * and turns it on once registration commits. Leaving native push for every account turns it off again.
 * `FcmAutoInitDeliveryTest` drives the same rules through the controller.
 */
@RunWith(RobolectricTestRunner::class)
class FcmAutoInitCoverageTest {
    /** The merged manifest the app actually ships with keeps auto-init off. */
    @Test
    fun mergedManifestKeepsAutoInitOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val metaData =
            context.packageManager
                .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData

        assertTrue(metaData?.containsKey(AUTO_INIT_KEY) == true)
        assertFalse(metaData!!.getBoolean(AUTO_INIT_KEY, true))
    }

    private companion object {
        const val AUTO_INIT_KEY = "firebase_messaging_auto_init_enabled"
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val SYNC = "$STATE/NotificationDeliveryControllerNativePushSync.kt"
        const val SELECTION = "$STATE/NotificationDeliveryControllerModeSelection.kt"
        const val AUTO_INIT = "$STATE/NotificationDeliveryControllerFcmAutoInit.kt"
        const val PUSH_CLEARS = "$STATE/NotificationDeliveryControllerPushClears.kt"
        const val MODE_OWNERSHIP = "$STATE/NotificationDeliveryControllerModeOwnership.kt"
        const val ADMISSION = "$STATE/NotificationDeliveryControllerFcmAutoInitAdmission.kt"
    }
}
