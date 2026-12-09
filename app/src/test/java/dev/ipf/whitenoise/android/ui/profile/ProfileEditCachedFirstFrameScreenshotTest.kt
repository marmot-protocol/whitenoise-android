package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual first-frame contract for #2178: cached profile data paints before the async refresh returns. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileEditCachedFirstFrameScreenshotTest : ShotsComposeV2Test() {
    @Test fun cachedProfileOwnsTheFirstRenderedFrame() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(ShotsFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts =
                    listOf(ShotsFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
                activeAccountRef = ACCOUNT_REF,
            )
        val cached =
            profileEditMetadata(
                displayName = "Cached Alice",
                about = "This cached bio is ready immediately.",
                picture = "",
                banner = "",
                nip05 = "alice@example.com",
                lud16 = "alice@getalby.com",
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                ProfileEditScreen(
                    appState = appState,
                    onBack = {},
                    cachedProfile = { cached },
                    loadProfile = { awaitCancellation() },
                    resolveAddress = { null },
                    resolveLightning = { true },
                )
            }
        }
        composeRule.onNodeWithTag("profile.name_field").assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_HERO_LOADING_TAG).assertDoesNotExist()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/profile_edit_cached_first_frame_light.png")
    }

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val ACCOUNT_ID = "0101010101010101010101010101010101010101010101010101010101010101"
    }
}
