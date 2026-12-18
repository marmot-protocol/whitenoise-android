package dev.ipf.whitenoise.android.ui.common

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientPersonRow
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real picker hit testing against an in-memory follow with no relay or persisted contact changes. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class LookalikeRecipientDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Tapping a warning selects the displayed account. A replacement row must lose the old warning. */
    @Test
    fun tappingLookalikeSelectsTheCandidateAndReusingTheRowClearsTheWarning() {
        val account = "picker-test"
        val own = "ab".repeat(32)
        val trusted = "cd".repeat(32)
        val stranger = "ef".repeat(32)
        val follows = FollowedPeople.of(listOf(trusted), own, account)
        val warning = compose.activity.getString(R.string.lookalike_warning_high_title)
        val app =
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
                ).apply {
                    profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(trusted, null, "Alice", null))
                    profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(stranger, null, "Ａlice", null))
                }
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
}
