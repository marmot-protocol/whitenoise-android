package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.pm.PackageManager
import dev.ipf.whitenoise.android.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceivedApkFlavorContractTest {
    @Test
    fun mergedManifestPermissionMatchesTheCompiledDistributionPolicy() {
        val context = RuntimeEnvironment.getApplication()
        val requestedPermissions =
            context.packageManager
                .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions
                .orEmpty()

        assertEquals(
            BuildConfig.SELF_UPDATE_ENABLED,
            requestedPermissions.contains("android.permission.REQUEST_INSTALL_PACKAGES"),
        )
    }

    /** Only the Zapstore distribution may self-update; Play must never request package installs. */
    @Test
    fun onlyZapstoreBuildsSelfUpdate() {
        assertEquals(BuildConfig.FLAVOR.endsWith("Zapstore"), BuildConfig.SELF_UPDATE_ENABLED)
    }
}
