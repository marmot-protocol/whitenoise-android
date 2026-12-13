package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME
import dev.ipf.whitenoise.android.media.REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MediaAutoDownloadMatrix
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Behaviour contract of Data Usage: network switches save at once, reset and queue controls act on the account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
class DataUsageScreenBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val preferences by lazy { context.getSharedPreferences("data-usage-behaviour-test", Context.MODE_PRIVATE) }
    private lateinit var appState: WhiteNoiseAppState

    /** Starts from cleared preferences so the matrix is the shipped default and nothing is paused. */
    @Test fun publicLinkPreviewsStartOffAndPersistForOnlyTheSendingAccount() {
        togglePublicLinkPreviews(enabled = true)
        assertFalse(appState.publicJpegPreviewPreferences.enabled("another-account"))
        togglePublicLinkPreviews(enabled = false)
    }

    /** A wipe's retention pass that predates this account must not block its switch (#3623). */
    @Test fun accountPublishedAfterAWipeCanTurnOnPublicLinkPreviews() {
        composeRule.runOnIdle { appState.publicJpegPreviewPreferences.retainAccounts(listOf("cd".repeat(32))) }
        togglePublicLinkPreviews(enabled = true)
    }

    /** Remote GIF auto-loading starts off and persists only for the active account. */
    @Test fun remoteGiphyAutoLoadStartsOffAndPersistsForOnlyTheActiveAccount() {
        assertFalse(appState.remoteGiphyAutoLoadPreferences.enabled("ab".repeat(32)))
        toggleRemoteGiphyAutoLoad(enabled = true)
        assertFalse(appState.remoteGiphyAutoLoadPreferences.enabled("another-account"))
        toggleRemoteGiphyAutoLoad(enabled = false)
    }

    /** Clicks the remote GIPHY switch and waits until the save settles and the stored choice equals [enabled]. */
    private fun toggleRemoteGiphyAutoLoad(enabled: Boolean) {
        val tag = "data_usage.remote_giphy_auto_load"
        composeRule.onNodeWithTag(tag).assertIsEnabled().performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() &&
                appState.remoteGiphyAutoLoadPreferences.enabled("ab".repeat(32)) == enabled
        }
    }

    private fun togglePublicLinkPreviews(enabled: Boolean) {
        val tag = "data_usage.public_jpeg_previews"
        composeRule.onNodeWithTag(tag).assertIsEnabled().performClick()
        // The choice is persisted on IO before the UI re-enables the switch.
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() &&
                appState.publicJpegPreviewPreferences.enabled("ab".repeat(32)) == enabled
        }
    }

    /** Clears stored preferences and builds a fresh single-account app state. */
    @Before
    fun setUp() {
        preferences.edit().clear().commit()
        context
            .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences(REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, "ab".repeat(32))),
                activeAccountRef = ACCOUNT_REF,
                preferences = preferences,
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { DataUsageScreen(appState = appState, onBack = {}) }
        }
    }

    /** A network switch in the Photos dialog writes the matrix at once; Done leaves the row summary updated. */
    @Test fun photosNetworkSwitchWritesImmediately() {
        composeRule.onAllNodesWithText(METERED_SUMMARY).assertCountEquals(0)
        composeRule.onNodeWithText("Photos").performClick()
        composeRule.onNodeWithTag("download.network.WiFi").performClick()
        composeRule.runOnIdle {
            val matrix = appState.mediaAutoDownloadMatrix
            assertFalse(matrix.isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi))
        }
        composeRule.onNodeWithText("Done").performClick()
        composeRule.onNodeWithText("Mobile data").assertExists()
        composeRule.onNodeWithText("Reset download settings").assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(MediaAutoDownloadMatrix.DEFAULT, appState.mediaAutoDownloadMatrix) }
        composeRule.onNodeWithText("Reset download settings").assertIsNotEnabled()
    }

    /** Photos omit metered networks by default, and an explicit opt-in adds them back (#2699). */
    @Test fun photosExcludeMeteredNetworksUntilExplicitlyEnabled() {
        composeRule.runOnIdle {
            assertFalse(
                appState.mediaAutoDownloadMatrix
                    .isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered),
            )
        }
        composeRule.onAllNodesWithText(METERED_SUMMARY).assertCountEquals(0)
        composeRule.onNodeWithText("Photos").performClick()
        composeRule.onNodeWithTag("download.network.Metered").performClick()
        composeRule.runOnIdle {
            assertTrue(
                appState.mediaAutoDownloadMatrix
                    .isEnabled(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered),
            )
        }
        composeRule.onNodeWithText("Done").performClick()
        composeRule.onNodeWithText(METERED_SUMMARY).assertExists()
        composeRule.onNodeWithText("Reset download settings").assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(MediaAutoDownloadMatrix.DEFAULT, appState.mediaAutoDownloadMatrix) }
    }

    /** Files download nowhere by default and say so. */
    @Test fun filesShowNeverAtDefaults() {
        composeRule.onNodeWithText("Never").assertExists()
        composeRule.onNodeWithText("Reset download settings").assertIsNotEnabled()
    }

    /** Stop asks for confirmation, then pauses the queue; the row turns into Restart and resumes on tap. */
    @Test fun stopAsksForConfirmationThenPausesAndRestarts() {
        composeRule.onNodeWithText("Stop automatic downloads").performClick()
        composeRule.onNodeWithText(STOP_CONFIRMATION).assertExists()
        composeRule.runOnIdle { assertFalse(appState.automaticAttachmentDownloadsPaused()) }
        composeRule.onNodeWithTag("download.stop.confirm").performClick()
        composeRule.runOnIdle { assertTrue(appState.automaticAttachmentDownloadsPaused()) }
        composeRule.onNodeWithText("Automatic downloads are paused").assertExists()
        composeRule.onNodeWithText("Restart automatic downloads").performClick()
        composeRule.runOnIdle { assertFalse(appState.automaticAttachmentDownloadsPaused()) }
        composeRule.onNodeWithText("Auto-downloads follow your network rules").assertExists()
    }

    /** The quality dialog shows each option with its size hint and writes the tapped one. */
    @Test fun qualityDialogWritesTheChoice() {
        assertEquals(MediaQuality.Standard, appState.mediaQuality)
        composeRule.onNodeWithText("Media quality").performClick()
        composeRule.onNodeWithText("~1.5 MB per photo, quality over data").assertExists()
        composeRule.onNodeWithText("High").performClick()
        composeRule.runOnIdle { assertEquals(MediaQuality.High, appState.mediaQuality) }
        composeRule.onNodeWithText("Original").assertDoesNotExist()
        composeRule.onNodeWithText("High").assertExists()
    }

    /** Low-data mode pauses auto-downloads, caps quality to Low, and restores saved choices when turned off. */
    @Test fun lowDataModeToggleCapsAndRestoresSavedSettings() {
        composeRule.onNodeWithText("Media quality").performClick()
        composeRule.onNodeWithText("High").performClick()
        composeRule.runOnIdle { assertEquals(MediaQuality.High, appState.mediaQuality) }

        composeRule.onNodeWithTag("data_usage.low_data_mode").performClick()
        composeRule.runOnIdle {
            assertTrue(appState.automaticAttachmentDownloadsPaused())
            assertEquals(MediaQuality.Low, appState.mediaQuality)
        }
        composeRule.onNodeWithText("Paused while low-data mode is on").assertExists()
        composeRule.onNodeWithText("Capped to low quality while low-data mode is on", substring = true).assertExists()
        composeRule.onNodeWithTag("data_usage.queue.action").assertIsNotEnabled()

        composeRule.onNodeWithTag("data_usage.low_data_mode").performClick()
        composeRule.runOnIdle {
            assertFalse(appState.automaticAttachmentDownloadsPaused())
            assertEquals(MediaQuality.High, appState.mediaQuality)
        }
        composeRule.onNodeWithTag("data_usage.queue.action").assertIsEnabled()
        composeRule.onNodeWithText("High").assertExists()
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val METERED_SUMMARY = "Wi-Fi, Mobile data, Metered network"
        const val STOP_CONFIRMATION =
            "Clear queued auto-downloads for this profile? Active and manual downloads continue."
    }
}
