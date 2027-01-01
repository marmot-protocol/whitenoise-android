package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.firstFrameAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.robolectric.annotation.Config

/** Visible keyboard focus after the first Tab from a direct chat in production ChatsScreen. */
@OptIn(ExperimentalRoborazziApi::class, ExperimentalTestApi::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListKeyboardFocusScreenshotTest : ShotsComposeV2Test() {
    /** Captures the group row highlighted by a single Tab from the preceding direct chat. */
    @Test fun afterOneTabFromADirectChat() {
        val state = firstFrameAppState(ChatRowPortFixtures.ACCOUNT_REF, ChatRowPortFixtures.ACCOUNT_HEX)
        val direct = fixtureRow("b1".repeat(16), "Maya Chen", "See you at the trailhead.", 3uL, direct = true)
        val group = fixtureRow("b2".repeat(16), "Weekend plans", "I booked a table for six.", 2uL)
        val family = fixtureRow("b3".repeat(16), "Family", "Thanks for the photos!", 1uL)
        val rows = listOf(direct, group, family)
        val controller =
            ChatsController(
                appState = state,
                initialAccountRef = ChatRowPortFixtures.ACCOUNT_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        accountRef = ChatRowPortFixtures.ACCOUNT_REF,
                        activeAccountIdHex = ChatRowPortFixtures.ACCOUNT_HEX,
                        rows = rows.map(PresentedChatRowFfi::row),
                        groups = emptyList(),
                        memberIds = emptyList(),
                        profiles = emptyList(),
                        presentedRows = rows,
                    ),
                memberSnapshotLoader = { _, _ -> awaitCancellation() },
            )
        val mounted = mutableStateOf(true)
        lateinit var inputMode: InputModeManager
        try {
            composeRule.setContent {
                if (mounted.value) {
                    inputMode = LocalInputModeManager.current
                    ShotsTheme(darkTheme = true, amoled = true) {
                        ChatsScreen(state, controller, {}, { _, _, _, _ -> })
                    }
                }
            }
            val directRow = composeRule.onNodeWithTag("chat.row.${direct.row.groupIdHex}").assertIsDisplayed()
            val groupRow = composeRule.onNodeWithTag("chat.row.${group.row.groupIdHex}").assertIsDisplayed()
            composeRule.runOnIdle { check(inputMode.requestInputMode(InputMode.Keyboard)) }
            directRow.performSemanticsAction(SemanticsActions.RequestFocus) { check(it()) }
            directRow.performKeyInput { pressKey(Key.Tab) }
            groupRow.assertIsFocused()
            composeRule.waitForIdle()
            captureScreenRoboImage("src/test/snapshots/chat_list_after_one_tab_amoled.png")
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            composeRule.runOnIdle { controller.onCleared() }
        }
    }

    /** Seeds the list from a local presented row and a synthetic recent message. */
    private fun fixtureRow(
        groupId: String,
        title: String,
        message: String,
        order: ULong,
        direct: Boolean = false,
    ): PresentedChatRowFfi {
        val base = presentedRow(groupId)
        val messageRow = checkNotNull(ChatRowPortFixtures.item(preview = message).projection)
        val preview = checkNotNull(messageRow.lastMessage)
        val secondsAgo = (3uL - order) * 5uL * 60uL
        val peer = ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX.takeIf { direct }
        return base.copy(
            row =
                base.row.copy(
                    title = title,
                    groupName = title.takeUnless { direct }.orEmpty(),
                    activitySortAt = order,
                    lastMessage = preview.copy(timelineAt = preview.timelineAt - secondsAgo),
                    conversationKind = if (direct) ChatConversationKindFfi.DIRECT else ChatConversationKindFfi.GROUP,
                ),
            preview = SelectedChatPreviewFfi.Message,
            presentation =
                base.presentation.copy(
                    title = PresentationTextFfi.Literal(title),
                    peerId = peer,
                    resolution = PresentationResolutionFfi.CACHED,
                    titleSource = if (direct) PresentationSourceFfi.PEER_PROFILE else base.presentation.titleSource,
                    avatar =
                        if (peer == null) {
                            base.presentation.avatar
                        } else {
                            SelectedAvatarFfi.Placeholder(peer, PresentationSourceFfi.PEER_FALLBACK)
                        },
                    avatarSource = if (direct) PresentationSourceFfi.PEER_FALLBACK else base.presentation.avatarSource,
                ),
        )
    }
}
