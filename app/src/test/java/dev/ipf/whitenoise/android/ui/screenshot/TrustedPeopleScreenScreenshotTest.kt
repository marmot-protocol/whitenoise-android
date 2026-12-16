package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.OFFICIAL_VERIFIED_BADGE_COMPACT_TAG
import dev.ipf.whitenoise.android.ui.settings.TrustedPeopleScreen
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for Manage trusted people across themes, RTL, 200% font scale, and empty/populated states. */
@Config(qualifiers = "w360dp-h1000dp-mdpi")
class TrustedPeopleScreenScreenshotTest : ShotsComposeTest() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Populated allowlist with a verified account and two contacts sharing a display name with distinct keys. */
    @Test fun trustedPeoplePopulatedLight() =
        capture(
            name = "trusted_people_populated_light",
            look = ShotsLook.Light,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = setOf(ALICE_1_HEX, ALICE_2_HEX, SUPPORT_HEX),
        )

    /** Restricted audience with an empty allowlist in AMOLED dark theme shows the blocking callout clearly. */
    @Test fun trustedPeopleRestrictedEmptyAmoled() =
        capture(
            name = "trusted_people_restricted_empty_amoled",
            look = ShotsLook.Amoled,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = emptySet(),
        )

    /** RTL at 200% font scale: wrapping identity rows, search field, and mirrored navigation chrome. */
    @Test fun trustedPeopleRtlLargeFont() =
        capture(
            name = "trusted_people_rtl_large_font",
            look = ShotsLook.LargeRtl,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = setOf(ALICE_1_HEX),
        )

    private fun capture(
        name: String,
        look: ShotsLook,
        audience: AutoFetchSenderAudienceFfi,
        trusted: Set<String>,
    ) {
        val preferences = ShotsSettingsFixtures.clearedPrefs("trusted-people-screenshot-$name", context)
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, SELF_HEX)),
                activeAccountRef = ACCOUNT_REF,
                preferences = preferences,
                profileDisplayNameReader = { hex ->
                    when (hex.lowercase()) {
                        ALICE_1_HEX, ALICE_2_HEX -> "Alice"
                        SUPPORT_HEX -> "White Noise Support"
                        else -> null
                    }
                },
            ).also { state ->
                state.runtimeMirrors.trustedFetch.installForTest(
                    accountRef = ACCOUNT_REF,
                    status = TrustedFetchLoadStatus.Ready,
                    senderAudience = audience,
                    trustedSenders = trusted,
                )
            }
        composeRule.setThemedContent(look) { TrustedPeopleScreen(appState = appState, onBack = {}) }
        composeRule.waitForIdle()
        if (SUPPORT_HEX in trusted) {
            composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertIsDisplayed()
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        val SELF_HEX = "11".repeat(32)
        val ALICE_1_HEX = "aa".repeat(32)
        val ALICE_2_HEX = "bb".repeat(32)
        val SUPPORT_HEX = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
    }
}
