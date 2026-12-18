package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.AccountKeysScreen
import dev.ipf.whitenoise.android.ui.settings.WIPE_ACTION_TAG
import org.junit.Test
import org.robolectric.annotation.Config

/** Profile keys pinned in every theme, at RTL 200 % scrolled to the wipe action, and for an Amber-signed account. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AccountKeysScreenScreenshotTest : ShotsComposeTest() {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    @Test fun profileKeysLight() = capture("profile_keys_light")

    /** RTL at 200 % still reaches the terminal wipe action. */
    @Test fun profileKeysLargeRtlReachesWipe() {
        capture("profile_keys_dark_large_rtl", ShotsLook.DarkLargeRtl, scrollTo = hasTestTag(WIPE_ACTION_TAG))
        composeRule.onNodeWithTag(WIPE_ACTION_TAG).assertIsDisplayed()
    }

    @Test fun profileKeysPurposeAmoled() {
        capture("profile_keys_purpose_amoled", ShotsLook.Amoled, scrollTo = hasTestTag("profile_keys.export_raw"))
    }

    /** The purpose and safety explanation stays reachable at 200 % in RTL. */
    @Test fun profileKeysPurposeLargeRtl() {
        val purpose = hasText(app.getString(R.string.profile_private_key_use_help))
        capture(null, ShotsLook.LargeRtl, scrollTo = purpose)
        composeRule.onNode(purpose).assertIsDisplayed()
    }

    /** Amber-signed account: the callout replaces the private key and export groups. */
    @Test fun profileKeysAmberLight() = capture("profile_keys_amber_light", localSigning = false)

    @Test fun noActiveAccountShowsNoKeyOrSignOutActions() = capture("profile_keys_empty", empty = true)

    private fun capture(
        snapshotName: String?,
        look: ShotsLook = ShotsLook.Light,
        scrollTo: SemanticsMatcher? = null,
        localSigning: Boolean = true,
        empty: Boolean = false,
    ) {
        val appState =
            if (empty) {
                ShotsSettingsFixtures.settingsAppState("missing-fixture-account", context = app)
            } else {
                accountState(localSigning)
            }
        composeRule.setScaledContent(look) { AccountKeysScreen(appState = appState, onBack = {}) }
        if (scrollTo != null) composeRule.onNode(hasScrollAction()).performScrollToNode(scrollTo)
        if (snapshotName != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshotName.png")
    }

    private fun accountState(localSigning: Boolean): WhiteNoiseAppState {
        val account =
            ShotsFixtures
                .account("personal", ACCOUNT_HEX)
                .copy(localSigning = localSigning, externalSigning = !localSigning)
        return ShotsSettingsFixtures.settingsAppState("personal", listOf(account), context = app).also {
            it.profiles.npubs.put(ACCOUNT_HEX, NPUB)
        }
    }

    private companion object {
        const val ACCOUNT_HEX = "0101010101010101010101010101010101010101010101010101010101010101"
        const val NPUB = "npub1qy352hw5xrsq5k6x5t5vnpqx4lhfv3q8jqk9x0h5q6x5t5vnpq"
    }
}
