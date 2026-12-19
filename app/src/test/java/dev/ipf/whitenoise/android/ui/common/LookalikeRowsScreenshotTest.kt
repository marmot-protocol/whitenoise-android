package dev.ipf.whitenoise.android.ui.common

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.dismissLookalikeWarning
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientPersonRow
import dev.ipf.whitenoise.android.ui.group.GroupMemberRosterRow
import dev.ipf.whitenoise.android.ui.group.detailsController
import dev.ipf.whitenoise.android.ui.group.detailsGroup
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.awaitTextDisplayed
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class LookalikeRowsScreenshotTest : ShotsComposeV2Test() {
    /** Drop cached picture fixtures between test cases and retries. */
    @After
    fun clearPictureFixtures() = AvatarImageLoader.clear()

    @Test fun light() = capture("light")

    @Test fun dark() = capture("dark", dark = true)

    @Test fun amoled() = capture("amoled", dark = true, amoled = true)

    @Test fun largeRtl() = capture("rtl_200", dark = true, amoled = true, large = true)

    /** Verifies selecting a lookalike picker row and dismissing one caution pair without hiding higher warnings. */
    @Test
    fun selectionAndPairDismissal() {
        val state = emptyAppState()
        var selections = 0
        mountLookalikeRows(state, onSelect = { selections++ })
        composeRule.onNodeWithText("Possible impersonator").performClick()
        composeRule.runOnIdle {
            assertEquals(1, selections)
            state.dismissLookalikeWarning(ACCOUNT_REF, PEER_B, PEER_A)
        }
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Similar name").fetchSemanticsNodes().isEmpty() }
        composeRule.onNodeWithText("Possible impersonator").assertIsDisplayed()
    }

    /** A copied picture warns until local metadata replaces it. Unrelated stripes leave the row quiet. */
    @Test
    fun similarPicture() {
        val knownUrl = "https://example.test/known-screenshot-picture"
        val candidateUrl = "https://example.test/candidate-screenshot-picture"
        val refreshedUrl = "https://example.test/refreshed-screenshot-picture"
        val state = emptyAppState()
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER_A, null, "Alice", knownUrl))
        val follows = FollowedPeople.of(listOf(PEER_A), ACCOUNT_HEX, ACCOUNT_REF)
        val candidate =
            RecipientSearch.Candidate(
                PEER_B,
                "Riley",
                "",
                searchProfile = profile("Riley").copy(picture = candidateUrl),
            )
        val avatar = cachedFixturePicture()
        AvatarImageLoader.putCached(knownUrl, avatar)
        AvatarImageLoader.putCached(candidateUrl, avatar)
        composeRule.setContent {
            ShotsTheme {
                CompositionLocalProvider(LocalFollowedPeople provides follows) {
                    ProvideLookalikeRows(state) {
                        Surface(Modifier.fillMaxWidth().testTag("picture-lookalike")) {
                            val avatarUrl = state.contactAvatarSource(PEER_B) ?: candidateUrl
                            RecipientPersonRow(NewMessagePerson(candidate, "Search result", avatarUrl), onClick = {})
                        }
                    }
                }
            }
        }
        composeRule.awaitTextDisplayed("Similar profile picture")
        composeRule.onNodeWithTag("picture-lookalike").captureRoboImage("src/test/snapshots/lookalike_picture_row.png")
        composeRule.runOnIdle {
            AvatarImageLoader.putCached(refreshedUrl, stripedPicture(Color.BLUE, Color.YELLOW, Color.RED))
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER_B, null, "Riley", refreshedUrl))
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Similar profile picture").fetchSemanticsNodes().isEmpty()
        }

        composeRule.runOnIdle { AvatarImageLoader.putCached(refreshedUrl, avatar) }
        composeRule.awaitTextDisplayed("Similar profile picture")
        composeRule.runOnIdle {
            AvatarImageLoader.putCached(knownUrl, stripedPicture(Color.BLACK, Color.WHITE, Color.BLACK))
            AvatarImageLoader.putCached(refreshedUrl, stripedPicture(Color.BLUE, Color.YELLOW, Color.RED))
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Similar profile picture").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Riley").assertIsDisplayed()
    }

    /** Supplies a deterministic in-memory picture so the screenshot never needs an image fetch. */
    private fun cachedFixturePicture(): ImageBitmap {
        val pixels =
            IntArray(36 * 36) { if ((it / 36 / 4 + it % 36 / 4) % 2 == 0) 0xFFA8BDB0.toInt() else Color.DKGRAY }
        return Bitmap.createBitmap(pixels, 36, 36, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    /** Creates three identical luminance bands with different colors across the two picture fixtures. */
    private fun stripedPicture(
        top: Int,
        middle: Int,
        bottom: Int,
    ): ImageBitmap {
        val colors = intArrayOf(top, middle, bottom)
        val pixels = IntArray(36 * 36) { colors[it / 36 / 12] }
        return Bitmap.createBitmap(pixels, 36, 36, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    /** Render all three warning levels together and verify the visual baseline for this theme configuration. */
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        large: Boolean = false,
    ) {
        mountLookalikeRows(emptyAppState(), dark = dark, amoled = amoled, large = large)
        composeRule.onNodeWithTag("lookalikes").captureRoboImage("src/test/snapshots/lookalike_rows_$name.png")
    }

    /** Mounts all three lookalike warning levels under the v2 standard test dispatcher. */
    private fun mountLookalikeRows(
        state: WhiteNoiseAppState,
        dark: Boolean = false,
        amoled: Boolean = false,
        large: Boolean = false,
        onSelect: () -> Unit = {},
    ) {
        state.setContactNickname(PEER_A, "Alice")
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER_B, null, "Alice", null))
        val follows = FollowedPeople.of(emptyList(), ACCOUNT_HEX, ACCOUNT_REF)
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (large) 2f else 1f, rtl = large) {
                CompositionLocalProvider(LocalFollowedPeople provides follows) {
                    ProvideLookalikeRows(state) {
                        Surface(Modifier.fillMaxWidth().testTag("lookalikes")) {
                            Column(Modifier.padding(vertical = WhiteNoiseSpacing.Related)) {
                                RosterRow(state)
                                PickerRows(onSelect)
                            }
                        }
                    }
                }
            }
        }
        composeRule.awaitTextDisplayed("Similar name")
        composeRule.awaitTextDisplayed("Possible impersonator")
        composeRule.awaitTextDisplayed("Unofficial account")
        composeRule.onNodeWithText("Member").assertIsDisplayed()
    }

    /** Keep the member role visible alongside a neutral first-name match. */
    @Composable
    private fun RosterRow(state: WhiteNoiseAppState) {
        val person = remember { member(PEER_B, local = false) }
        val controller =
            remember {
                detailsController(detailsGroup(), membersOverride = listOf(person), appStateOverride = state).controller
            }
        GroupMemberRosterRow(
            appState = state,
            controller = controller,
            member = person,
            index = 0,
            count = 1,
            isSelfRow = false,
            mutationPending = false,
            nativeGroup = remember { Any() },
            suppressChrome = { false },
        )
    }

    /** Show a styled name and a published brand claim on separate selectable rows. */
    @Composable
    private fun PickerRows(onSelect: () -> Unit) {
        val styled = RecipientSearch.Candidate("c1".repeat(32), "Alice", "", searchProfile = profile("Ａlice"))
        val brand =
            RecipientSearch.Candidate("c2".repeat(32), "White Noise", "", searchProfile = profile("White Noise"))
        RecipientPersonRow(
            person = NewMessagePerson(styled, "Search result", null),
            count = 2,
            selectionState = false,
            onClick = onSelect,
        )
        RecipientPersonRow(
            person = NewMessagePerson(brand, null, null),
            secondaryContent = { Text("Selected") },
            index = 1,
            count = 2,
            selectionState = true,
            onClick = onSelect,
        )
    }
}
