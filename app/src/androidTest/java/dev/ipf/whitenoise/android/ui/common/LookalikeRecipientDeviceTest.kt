package dev.ipf.whitenoise.android.ui.common

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientPersonRow
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real picker hit testing against an in-memory follow with no relay or persisted contact changes. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class LookalikeRecipientDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Drop in-memory picture fixtures even when an assertion fails before replacement. */
    @After
    fun clearPictureFixtures() = AvatarImageLoader.clear()

    /** Tapping a warning selects the displayed account. A replacement row must lose the old warning. */
    @Test
    fun tappingLookalikeSelectsTheCandidateAndReusingTheRowClearsTheWarning() {
        val account = "picker-test"
        val own = "ab".repeat(32)
        val trusted = "cd".repeat(32)
        val stranger = "ef".repeat(32)
        val follows = FollowedPeople.of(listOf(trusted), own, account)
        val warning = compose.activity.getString(R.string.lookalike_warning_high_title)
        val app = createApp(account, own)
        compose.runOnIdle {
            app.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(trusted, null, "Alice", null))
            app.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(stranger, null, "Ａlice", null))
        }
        var selected by mutableStateOf<String?>(null)
        compose.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalFollowedPeople provides follows) {
                    ProvideLookalikeRows(app) {
                        val candidate =
                            if (selected == stranger) {
                                RecipientSearch.Candidate(trusted, "Alice", "")
                            } else {
                                RecipientSearch.Candidate(stranger, "Ａlice", "")
                            }
                        RecipientPersonRow(
                            person = NewMessagePerson(candidate, null, null),
                            onClick = { selected = candidate.accountIdHex },
                        )
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(warning).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(warning, useUnmergedTree = true).assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithText("Alice").assertIsDisplayed()
        compose.onNodeWithText(warning).assertDoesNotExist()
    }

    /** The same row warns once both pictures are resident, then clears when the stranger replaces theirs. */
    @Test
    fun warnsForACachedPublicPictureAndUpdatesWhenItChanges() {
        val account = "picker-picture-test"
        val own = "ac".repeat(32)
        val trusted = "ce".repeat(32)
        val stranger = "ea".repeat(32)
        val knownUrl = "https://example.test/known-picker-picture"
        val strangerUrl = "https://example.test/stranger-picker-picture"
        val follows = FollowedPeople.of(listOf(trusted), own, account)
        val warning = compose.activity.getString(R.string.lookalike_warning_picture_title)
        val app = createApp(account, own)
        compose.runOnIdle {
            app.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(trusted, null, "Alice", knownUrl))
            app.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(stranger, null, "Riley", strangerUrl))
            AvatarImageLoader.putCached(knownUrl, picture().asImageBitmap())
        }
        compose.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalFollowedPeople provides follows) {
                    ProvideLookalikeRows(app) {
                        val candidate = RecipientSearch.Candidate(stranger, "Riley", "")
                        RecipientPersonRow(NewMessagePerson(candidate, null, null), onClick = {})
                    }
                }
            }
        }
        compose.onNodeWithText("Riley").assertIsDisplayed()
        compose.onNodeWithText(warning).assertDoesNotExist()
        compose.runOnIdle { AvatarImageLoader.putCached(strangerUrl, picture().asImageBitmap()) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(warning).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(warning, useUnmergedTree = true).assertIsDisplayed()

        val different = Bitmap.createBitmap(18, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        compose.runOnIdle { AvatarImageLoader.putCached(strangerUrl, different.asImageBitmap()) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(warning).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Riley").assertIsDisplayed()
    }

    /** Starts a picker-only app state backed by local metadata fixtures. */
    private fun createApp(
        account: String,
        own: String,
    ): WhiteNoiseAppState =
        compose.runOnIdle {
            WhiteNoiseAppState(
                context = compose.activity.applicationContext,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { own },
                accounts = listOf(AccountSummaryFfi(account, own, true, false, false, true, false)),
                activeAccountRef = account,
                profileReader = { null },
                profileDisplayNameReader = { null },
                profileRefreshRequest = {},
                schedulePushWakeRecovery = { false },
                marmotRuntimeFactory = { error("Offline picker") },
            )
        }

    /** Supplies a distinct thumbnail through the same hardware display conversion as a loaded avatar. */
    private fun picture(): Bitmap {
        val pixels = IntArray(36 * 36) { if ((it / 36 / 4 + it % 36 / 4) % 2 == 0) Color.YELLOW else Color.BLUE }
        return DisplayBitmaps.toHardwareForDisplay(Bitmap.createBitmap(pixels, 36, 36, Bitmap.Config.ARGB_8888))
    }
}
