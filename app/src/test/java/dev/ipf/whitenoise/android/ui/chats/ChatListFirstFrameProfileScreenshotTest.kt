package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.input.TextFieldValue
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.AvatarLoaderResetRule
import dev.ipf.whitenoise.android.ui.featureUserProfile
import dev.ipf.whitenoise.android.ui.firstFrameAppState
import dev.ipf.whitenoise.android.ui.firstFrameDirectGroup
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for #1534: the cached DM identity owns the first rendered row. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatListFirstFrameProfileScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val avatarReset = AvatarLoaderResetRule()

    @Test fun cachedDmProfileRendersInTheFirstChatRow() =
        runTest {
            val appState = warmedAppState()
            assertEquals(PEER_NAME, appState.chatMemberTitleCached(PEER_ID))
            assertEquals(PEER_AVATAR, appState.avatarUrl(PEER_ID))

            renderRow(appState, SCREENSHOT_TAG)
            composeRule.onNodeWithText(PEER_NAME).assertIsDisplayed()
            composeRule
                .onNodeWithTag(SCREENSHOT_TAG)
                .captureRoboImage("src/test/snapshots/chat_list_first_frame_cached_dm_profile_light.png")
        }

    @Test fun pinnedAccountDraftOwnsTheChatRowPreview() =
        runTest {
            val appState = warmedAppState()
            appState.draftStore.set(ACCOUNT_REF, GROUP_ID, TextFieldValue("wrong active-account draft"))
            appState.draftStore.set(PINNED_ACCOUNT_REF, GROUP_ID, TextFieldValue(PINNED_DRAFT))
            assertEquals(PINNED_DRAFT, appState.draftFor(PINNED_ACCOUNT_REF, GROUP_ID))

            renderRow(appState, PINNED_DRAFT_SCREENSHOT_TAG, accountRef = PINNED_ACCOUNT_REF)
            composeRule.onNodeWithText(PINNED_DRAFT, substring = true).assertExists()
            composeRule
                .onNodeWithTag(PINNED_DRAFT_SCREENSHOT_TAG)
                .captureRoboImage("src/test/snapshots/chat_list_pinned_account_draft_light.png")
        }

    private fun renderRow(
        appState: WhiteNoiseAppState,
        tag: String,
        accountRef: String? = null,
    ) {
        val item =
            ChatListItem(
                group = firstFrameDirectGroup(GROUP_ID, nostrGroupIdHex = "33".repeat(32)),
                latest = null,
                otherMemberAccount = PEER_ID,
                memberCount = 2,
                memberSnapshot = null,
            )
        composeRule.setFeatureShotSurface(darkTheme = false, useBackgroundColor = true) {
            Box(Modifier.fillMaxWidth().testTag(tag)) {
                if (accountRef != null) {
                    ChatRow(
                        item = item,
                        appState = appState,
                        accountRef = accountRef,
                        interactionsEnabled = false,
                        onClick = {},
                        onOpenProfile = {},
                    )
                } else {
                    ChatRow(
                        item = item,
                        appState = appState,
                        interactionsEnabled = false,
                        onClick = {},
                        onOpenProfile = {},
                    )
                }
            }
        }
    }

    private suspend fun warmedAppState(): WhiteNoiseAppState =
        firstFrameAppState(
            accountRef = ACCOUNT_REF,
            accountIdHex = ACCOUNT_ID,
            profileReader = { featureUserProfile(displayName = PEER_NAME, name = "alice", picture = PEER_AVATAR) },
            profileDisplayNameReader = { PEER_NAME },
        ).also { it.warmProfilePresentationsBlocking(listOf(PEER_ID)) }

    private companion object {
        const val SCREENSHOT_TAG = "chat-list-first-frame-cached-dm-profile"
        const val PINNED_DRAFT_SCREENSHOT_TAG = "chat-list-pinned-account-draft"
        const val ACCOUNT_REF = "primary"
        const val PINNED_ACCOUNT_REF = "notification-target"
        const val PINNED_DRAFT = "Pinned account draft"
        val ACCOUNT_ID = "11".repeat(32)
        val PEER_ID = "22".repeat(32)
        val GROUP_ID = "44".repeat(32)
        const val PEER_NAME = "Alice"
        const val PEER_AVATAR = "https://profiles.example/alice.jpg"
    }
}
