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

/** The per-account media matrix and developer gating that [AppHostSettings] owns, over real preferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AppHostSettingsTest {
    private lateinit var preferences: SharedPreferences
    private val host = RecordingHost()

    /** Each case starts from an empty preference store and no bound account. */
    @Before
    fun setUp() {
        preferences =
            ApplicationProvider
                .getApplicationContext<Context>()
                .getSharedPreferences("app-host-settings-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
    }

    /** The default is safe, and the same choice loads after a process or account change. */
    @Test
    fun fileConfirmationIsDeviceWideAndSurvivesReload() {
        val first = settings()
        assertTrue(first.askBeforeOpeningFiles)
        first.updateAskBeforeOpeningFiles(false)
        assertFalse(first.askBeforeOpeningFiles)
        host.activeAccountRef = "bob"
        val reloaded = settings()
        assertFalse(reloaded.askBeforeOpeningFiles)
        reloaded.updateAskBeforeOpeningFiles(true)
        assertTrue(settings().askBeforeOpeningFiles)
    }

    /** Debug rows render only while both switches are on, and each switch keeps its own value. */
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

    /** A toggle before the account resolves is shown but never written to a bucket another account would read. */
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

    /** Each account reads and writes its own matrix, so a switch reloads that account's choices. */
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

    /** The legacy device-wide choice moves to the first bound account once, then stops applying to later accounts. */
    @Test
    fun legacyGlobalChoiceMigratesToTheFirstBoundAccountOnce() {
        preferences.edit().putString(LEGACY_KEY, "never").commit()
        host.activeAccountRef = "alice"
        val settings = settings()
        // An unbound account must not consume the legacy value.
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

    /** The legacy `always` choice turns on every cell for the first bound account. */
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

    /** Whether the active matrix auto-downloads video while roaming, the cell these cases toggle. */
    private fun AppHostSettings.videoOnRoaming(): Boolean {
        val matrix = mediaAutoDownloadMatrix
        return matrix.isEnabled(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.Roaming)
    }

    /** Builds the owner over the test preferences and recording host. */
    private fun settings() = AppHostSettings(preferences, Mutex(), host)

    /** Resolves account labels from a test map and commits preference edits synchronously. */
    private inner class RecordingHost : AppHostSettingsHost {
        val accounts = mutableMapOf<String, String>()
        override var activeAccountRef: String? = null
        override val mutationsScope: CoroutineScope get() = error("not used by these cases")
        var permissionRefreshes = 0

        /** Returns the hex for a bound label, or null while it is unresolved. */
        override fun accountIdHex(accountRef: String): String? = accounts[accountRef]

        /** Commits the edit immediately so each assertion reads the durable value. */
        override fun persistHostSetting(edit: SharedPreferences.Editor.() -> Unit) {
            preferences.edit().apply(edit).commit()
        }

        /** Not reached by the matrix and developer-mode paths. */
        override fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt {
            error("not used by these cases")
        }

        /** Counts permission refreshes requested after a persisted matrix change. */
        override fun refreshNativeAttachmentPermissions(): Job? {
            permissionRefreshes++
            return null
        }

        /** Screenshot changes are not exercised here. */
        override fun notifyAllowChatScreenshotsChanged(enabled: Boolean) = Unit

        /** Notices are not exercised here. */
        override fun presentTransient(
            titleRes: Int,
            kind: TransientNoticeKind,
        ) = Unit
    }

    private companion object {
        const val LEGACY_KEY = "media_auto_download"
        const val ALICE_HEX = "a1"
        const val BOB_HEX = "b2"

        /** The per-account preference key the owner writes for [hex]. */
        fun matrixKey(hex: String) = AppHostSettings.MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX + hex
    }
}
