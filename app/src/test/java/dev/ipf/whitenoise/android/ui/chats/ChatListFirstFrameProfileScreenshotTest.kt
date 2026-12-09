package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for #1534: the cached DM identity owns the first rendered row. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatListFirstFrameProfileScreenshotTest : ShotsComposeV2Test() {
    @Before fun resetAvatarLoader() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    @After fun clearAvatarLoader() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    @Test fun cachedDmProfileRendersInTheFirstChatRow() =
        runTest {
            val appState = appState()
            appState.warmProfilePresentationsBlocking(listOf(PEER_ID))

            assertEquals(PEER_NAME, appState.chatMemberTitleCached(PEER_ID))
            assertEquals(PEER_AVATAR, appState.avatarUrl(PEER_ID))

            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxWidth().testTag(SCREENSHOT_TAG)) {
                            ChatRow(
                                item = directChatItem(),
                                appState = appState,
                                interactionsEnabled = false,
                                onClick = {},
                                onOpenProfile = {},
                            )
                        }
                    }
                }
            }
            composeRule.onNodeWithText(PEER_NAME).assertIsDisplayed()
            composeRule
                .onNodeWithTag(SCREENSHOT_TAG)
                .captureRoboImage("src/test/snapshots/chat_list_first_frame_cached_dm_profile_light.png")
        }

    @Test fun pinnedAccountDraftOwnsTheChatRowPreview() =
        runTest {
            val appState = appState()
            appState.warmProfilePresentationsBlocking(listOf(PEER_ID))
            appState.draftStore.set(ACCOUNT_REF, GROUP_ID, TextFieldValue("wrong active-account draft"))
            appState.draftStore.set(PINNED_ACCOUNT_REF, GROUP_ID, TextFieldValue(PINNED_DRAFT))
            assertEquals(PINNED_DRAFT, appState.draftFor(PINNED_ACCOUNT_REF, GROUP_ID))

            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxWidth().testTag(PINNED_DRAFT_SCREENSHOT_TAG)) {
                            ChatRow(
                                item = directChatItem(),
                                appState = appState,
                                accountRef = PINNED_ACCOUNT_REF,
                                interactionsEnabled = false,
                                onClick = {},
                                onOpenProfile = {},
                            )
                        }
                    }
                }
            }

            composeRule.onNodeWithText(PINNED_DRAFT, substring = true).assertExists()
            composeRule
                .onNodeWithTag(PINNED_DRAFT_SCREENSHOT_TAG)
                .captureRoboImage("src/test/snapshots/chat_list_pinned_account_draft_light.png")
        }

    private fun appState(): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ShotsFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(activeAccount()),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { peerProfile() },
            profileDisplayNameReader = { PEER_NAME },
            profileRefreshRequest = {},
        )
    }

    private fun activeAccount() = ShotsFixtures.account(ACCOUNT_REF, ACCOUNT_ID)

    private fun peerProfile() =
        UserProfileMetadataFfi(
            name = "alice",
            displayName = PEER_NAME,
            about = null,
            picture = PEER_AVATAR,
            nip05 = null,
            lud16 = null,
        )

    private fun directChatItem() =
        ChatListItem(
            group = directGroup(),
            latest = null,
            otherMemberAccount = PEER_ID,
            memberCount = 2,
            memberSnapshot = null,
        )

    private fun directGroup() =
        ShotsFixtures.group(
            groupIdHex = GROUP_ID,
            name = "",
            admins = emptyList(),
            nostrGroupIdHex = "33".repeat(32),
            encryptedMedia = ShotsFixtures.encryptedMedia(null),
        )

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
