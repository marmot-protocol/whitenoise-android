package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.ConnectivityManager
import dev.ipf.whitenoise.android.core.AvatarPreWarmPolicy
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.media.resolveCameraMediaQuality
import dev.ipf.whitenoise.android.updates.automaticUpdateNetworkAllowed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression invariants for host Low-data mode: off by default, non-destructively pauses automatic
 * downloads, caps outgoing media quality to Low, and disables background avatar pre-warm and
 * automatic update checks while preserving user preferences when turned off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BandwidthSaverModeInvariantsTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication().applicationContext
        hostPrefs().edit().clear().commit()
        AvatarPreWarmPolicy.attach(context)
    }

    @After
    fun tearDown() {
        hostPrefs().edit().clear().commit()
    }

    /** Sticker and GIF loads obey Android's saver on a paid mobile connection without changing preferences. */
    @Test
    fun automaticImagesResumeWhenDataSaverLifts() {
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account("account-a", "ab".repeat(32))),
                activeAccountRef = "account-a",
                preferences = hostPrefs(),
            )
        appState.network.activeNetworkTypesSnapshot =
            setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered)
        assertEquals(MediaAutoDownloadMatrix.DEFAULT, appState.mediaAutoDownloadMatrix)
        appState.network.systemSaverRestrictedSnapshot = true
        assertFalse(appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Image))
        appState.network.systemSaverRestrictedSnapshot = false
        assertTrue(appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Image))
    }

    /** Verifies Low-data mode defaults off and overlays caps non-destructively when enabled. */
    @Test
    fun lowDataModeDefaultsOffAndOverlaysCapsWithoutErasingSavedSettings() {
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account("account-a", "ab".repeat(32))),
                activeAccountRef = "account-a",
                preferences = hostPrefs(),
            )
        appState.updateMediaQuality(MediaQuality.High)
        val savedMatrix = appState.mediaAutoDownloadMatrix

        assertFalse(appState.lowDataMode)
        assertFalse(appState.automaticAttachmentDownloadsPaused())
        assertEquals(MediaQuality.High, appState.mediaQuality)
        assertEquals(MediaQuality.High, appState.savedMediaQuality())

        appState.updateLowDataMode(true)
        assertTrue(appState.lowDataMode)
        assertTrue(appState.automaticAttachmentDownloadsPaused())
        assertTrue(appState.isAutomaticDownloadPausedForAccount("account-a"))
        assertTrue(appState.automaticAttachmentPolicy("account-a").paused)
        assertFalse(appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Image))
        assertEquals(MediaQuality.Low, appState.mediaQuality)
        assertEquals(MediaQuality.High, appState.savedMediaQuality())
        assertEquals(savedMatrix, appState.mediaAutoDownloadMatrix)

        appState.updateLowDataMode(false)
        assertFalse(appState.lowDataMode)
        assertFalse(appState.automaticAttachmentDownloadsPaused())
        assertFalse(appState.automaticAttachmentPolicy("account-a").paused)
        assertEquals(MediaQuality.High, appState.mediaQuality)
        assertEquals(MediaQuality.High, appState.savedMediaQuality())
        assertEquals(savedMatrix, appState.mediaAutoDownloadMatrix)
    }

    /** Verifies persisted Low-data mode gates avatar pre-warm, automatic updates, and camera video quality. */
    @Test
    fun persistedLowDataModeGatesPreWarmAutomaticUpdatesAndCameraQuality() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        Shadows.shadowOf(connectivity).setDefaultNetworkActive(true)
        val marmotRoot = File(context.filesDir, MarmotClient.ROOT_DIRECTORY)
        marmotRoot.deleteRecursively()
        marmotRoot.mkdirs()
        hostPrefs()
            .edit()
            .putString("media_quality", MediaQuality.High.preferenceValue)
            .putBoolean(BandwidthSaverPolicy.LOW_DATA_MODE_KEY, false)
            .commit()

        assertFalse(
            "Fresh install without saved proxy or account must defer automatic update fetches",
            automaticUpdateNetworkAllowed(context),
        )
        File(marmotRoot, "accounts/test-account").mkdirs()

        assertFalse(BandwidthSaverPolicy.isLowDataModeEnabled(context))
        assertTrue(AvatarPreWarmPolicy.allowed())
        assertTrue(automaticUpdateNetworkAllowed(context))
        assertEquals(MediaQuality.High, resolveCameraMediaQuality(context))

        hostPrefs().edit().putBoolean(BandwidthSaverPolicy.LOW_DATA_MODE_KEY, true).commit()
        assertTrue(BandwidthSaverPolicy.isLowDataModeEnabled(context))
        assertFalse(AvatarPreWarmPolicy.allowed())
        assertFalse(automaticUpdateNetworkAllowed(context))
        assertEquals(MediaQuality.Low, resolveCameraMediaQuality(context))

        hostPrefs().edit().putBoolean(BandwidthSaverPolicy.LOW_DATA_MODE_KEY, false).commit()
        assertTrue(AvatarPreWarmPolicy.allowed())
        assertTrue(automaticUpdateNetworkAllowed(context))
        assertEquals(MediaQuality.High, resolveCameraMediaQuality(context))
    }

    /** Returns the host SharedPreferences file backed by [BandwidthSaverPolicy.HOST_PREFERENCES_NAME]. */
    private fun hostPrefs() =
        context.getSharedPreferences(
            BandwidthSaverPolicy.HOST_PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        )
}
