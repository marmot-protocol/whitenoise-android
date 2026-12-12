package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AppHostSettingsTest {
    private lateinit var preferences: SharedPreferences
    private val host = RecordingHost()

    @Before
    fun setUp() {
        preferences =
            ApplicationProvider
                .getApplicationContext<Context>()
                .getSharedPreferences("app-host-settings-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
    }

    @Test
    fun streamingDebugRequiresDeveloperMode() {
        val settings = settings()
        settings.updateDeveloperMode(true)
        assertFalse(settings.streamingDebugEnabled)
        settings.updateDeveloperMode(false)
        settings.updateStreamingDebugMode(true)
        assertFalse(settings.streamingDebugEnabled)
        settings.updateDeveloperMode(true)
        assertTrue(settings.streamingDebugEnabled)
        settings.updateDeveloperMode(false)
        assertTrue(settings.streamingDebugMode)
        assertFalse(settings.streamingDebugEnabled)
    }

    @Test
    fun unresolvedAccountKeepsTogglesInMemoryOnly() {
        host.activeAccountRef = "alice"
        val settings = settings()
        assertEquals(MediaAutoDownloadMatrix.DEFAULT, settings.mediaAutoDownloadMatrix)
        settings.setMediaAutoDownload(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Roaming, enabled = true)
        assertTrue(settings.videoOnRoaming())
        assertEquals(emptyMap<String, Any?>(), preferences.all)
        assertEquals(0, host.permissionRefreshes)
    }

    @Test
    fun matrixFollowsTheActiveAccount() {
        host.accounts["alice"] = ALICE_HEX
        host.accounts["bob"] = BOB_HEX
        host.activeAccountRef = "alice"
        val settings = settings()
        settings.setMediaAutoDownload(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Roaming, enabled = true)
        assertEquals(1, host.permissionRefreshes)
        host.activeAccountRef = "bob"
        settings.reloadMediaAutoDownloadMatrix()
        assertEquals(MediaAutoDownloadMatrix.DEFAULT, settings.mediaAutoDownloadMatrix)
        host.activeAccountRef = "alice"
        settings.reloadMediaAutoDownloadMatrix()
        assertTrue(settings.videoOnRoaming())
    }

    @Test
    fun legacyGlobalChoiceMigratesToTheFirstBoundAccountOnce() {
        preferences.edit().putString(LEGACY_KEY, "never").commit()
        host.activeAccountRef = "alice"
        val settings = settings()
        assertEquals("never", preferences.getString(LEGACY_KEY, null))
        host.accounts["alice"] = ALICE_HEX
        settings.reloadMediaAutoDownloadMatrix()
        assertEquals(MediaAutoDownloadMatrix(emptySet()), settings.mediaAutoDownloadMatrix)
        assertNull(preferences.getString(LEGACY_KEY, null))
        assertEquals(
            MediaAutoDownloadMatrix(emptySet()),
            MediaAutoDownloadMatrix.fromPreference(preferences.getString(matrixKey(ALICE_HEX), null)),
        )
        host.accounts["bob"] = BOB_HEX
        assertEquals(MediaAutoDownloadMatrix.DEFAULT, settings.loadMediaAutoDownloadMatrix("bob"))
    }

    @Test
    fun legacyAlwaysChoiceEnablesEveryCell() {
        preferences.edit().putString(LEGACY_KEY, "always").commit()
        host.accounts["alice"] = ALICE_HEX
        host.activeAccountRef = "alice"
        val matrix = settings().mediaAutoDownloadMatrix
        MediaAutoDownloadType.entries.forEach { type ->
            MediaAutoDownloadNetwork.entries.forEach { network ->
                assertTrue("$type on $network", matrix.isEnabled(type, network))
            }
        }
    }

    private fun AppHostSettings.videoOnRoaming(): Boolean =
        mediaAutoDownloadMatrix.isEnabled(
            MediaAutoDownloadType.Video,
            MediaAutoDownloadNetwork.Roaming,
        )

    private fun settings() = AppHostSettings(preferences, Mutex(), host)

    private inner class RecordingHost : AppHostSettingsHost {
        val accounts = mutableMapOf<String, String>()
        override var activeAccountRef: String? = null
        override val mutationsScope: CoroutineScope get() = error("not used by these cases")
        var permissionRefreshes = 0

        override fun accountIdHex(accountRef: String): String? = accounts[accountRef]

        override fun persistHostSetting(edit: SharedPreferences.Editor.() -> Unit) {
            preferences.edit().apply(edit).commit()
        }

        override fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt {
            error("not used by these cases")
        }

        override fun refreshNativeAttachmentPermissions(): Job? = null.also { permissionRefreshes++ }

        override fun notifyAllowChatScreenshotsChanged(enabled: Boolean) = Unit

        override fun presentTransient(
            titleRes: Int,
            kind: TransientNoticeKind,
        ) = Unit
    }

    private companion object {
        const val LEGACY_KEY = "media_auto_download"
        const val ALICE_HEX = "a1"
        const val BOB_HEX = "b2"

        fun matrixKey(hex: String) = AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX + hex
    }
}
