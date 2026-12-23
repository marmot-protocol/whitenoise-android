package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.ui.conversation.InvitationActions
import dev.ipf.whitenoise.android.ui.conversation.InviteKeyCheck
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual and semantic coverage for official verified badges and brand impersonation callouts. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class OfficialAccountIndicatorsScreenshotTest : ShotsComposeTest() {
    @Test fun light() = capture("light")

    @Test fun dark() = capture("dark", dark = true)

    @Test fun amoled() = capture("amoled", dark = true, amoled = true)

    @Test fun rtlLargeText() = capture("rtl_200", rtl = true, scale = 2f)

    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    OfficialAccountIndicatorsFixture()
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule
            .onAllNodesWithTag(OFFICIAL_VERIFIED_BADGE_TAG)
            .onFirst()
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Official verified account")
        composeRule
            .onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG)
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Official verified account")
        composeRule
            .onAllNodesWithTag(BRAND_IMPERSONATION_BANNER_TAG)
            .onFirst()
            .assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/official_account_indicators_$name.png")
    }
}

@Suppress("FunctionNaming")
@Composable
private fun OfficialAccountIndicatorsFixture() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("White Noise Support", style = MaterialTheme.typography.titleMedium)
                OfficialVerifiedBadge(compact = true)
            }
            OfficialVerifiedBadge()
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("support@whitenoise.chat", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(
                    painterResource(R.drawable.ic_verified_filled),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider()
        BrandImpersonationBanner()
        HorizontalDivider()
        InvitationActions(
            inviterName = "White Noise Support",
            mutationInFlight = false,
            onAccept = {},
            onDecline = {},
            keyCheck = InviteKeyCheck.CLEAR,
            retryKeys = {},
            inviterAccountId = SupportContact.NPUB,
        )
        InvitationActions(
            inviterName = "White Noise Support",
            mutationInFlight = false,
            onAccept = {},
            onDecline = {},
            keyCheck = InviteKeyCheck.CLEAR,
            retryKeys = {},
            inviterAccountId = "a".repeat(64),
            inviterNip05 = "help@whitenoise-support.com",
        )
    }
}
